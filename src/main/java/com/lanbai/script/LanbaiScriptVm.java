 package com.lanbai.script;

import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Java 17 / Minecraft 1.20.1 / Mojang official mappings。
 *
 * 使用方式：
 * CompilationResult compiled = LanbaiScriptVm.compile(source);
 * if (compiled.success()) {
 *     ExecutionResult result = compiled.vm().invokeEvent(
 *         "tick", new ScriptContext(level, sourceEntity, targetEntity, persistentState)
 *     );
 * }
 *
 * 语法示例：
 * script "counter" version 1
 * state counter = 0
 *
 * fn factorial(n) {
 *     if (n <= 1) { return 1; }
 *     return n * factorial(n - 1);
 * }
 *
 * on tick(e) {
 *     let tape = [0];
 *     let i = 0;
 *     while (i < 10) {
 *         tape[0] = tape[0] + 1;
 *         i = i + 1;
 *     }
 *     counter = counter + tape[0];
 *     if (e != null) {
 *         print("counter = " + counter);
 *     }
 * }
 *
 * 所有数字均为 Double。条件必须是 Boolean。
 * 列表和实体使用引用相等，其他类型使用值相等。
 * 列表支持字面量、下标读写以及 push/pop，可用于模拟可增长的纸带。
 * 循环和递归不受语言语法限制，但每次运行受指令预算和调用深度限制。
 *
 * state 的默认值只在传入 Map 尚无对应键时求值；已有 null 也视为已初始化。
 * state、列表和 Minecraft API 的修改立即生效；执行失败不会回滚已经产生的修改。
 *
 * invokeEvent 的 e 默认取 target，target 为 null 时取 source。
 * 可使用带 eventValue 参数的重载传入其他合法值。
 *
 * 自定义 API 是受信任的 Java 代码，应避免阻塞、无限循环以及主动绕过服务器线程规则。
 * 指令预算约束 DSL 指令，不能抢占执行中的 Java API 回调。
 */
public final class LanbaiScriptVm {
    private static final int MAX_SOURCE_LENGTH = 1_000_000;
    private static final int MAX_TOKENS = 200_000;
    private static final int MAX_CODE_WORDS = 1_000_000;
    private static final int MAX_FUNCTIONS = 4_096;
    private static final int MAX_LOCALS = 4_096;
    private static final int MAX_PARAMETERS = 256;
    private static final int MAX_PARSE_DEPTH = 256;
    private static final int MAX_STRING_LENGTH = 65_536;
    private static final int MAX_LIST_SIZE = 65_536;
    private static final int MAX_VALUE_DEPTH = 64;
    private static final int MAX_VALUE_NODES = 200_000;
    private static final int MAX_STATE_ENTRIES = 16_384;
    private static final int MAX_OPERAND_STACK = 262_144;

    public static final long DEFAULT_INSTRUCTION_BUDGET = 100_000;
    public static final int DEFAULT_MAX_CALL_DEPTH = 64;

    private final Program program;
    private final Map<String, ApiEntry> apis;

    private LanbaiScriptVm(Program program, Map<String, ApiEntry> apis) {
        this.program = program;
        this.apis = apis;
    }

    public Program program() {
        return program;
    }

    /**
     * 默认注册通用函数和 Minecraft API。编译错误通过返回值报告。
     */
    public static CompilationResult compile(String source) {
        try {
            return compile(source, createDefaultApiRegistry());
        } catch (Throwable error) {
            return new CompilationResult(false, null, errorText(error));
        }
    }

    /**
     * 使用指定注册表的快照编译。编译后修改注册表不会影响已有虚拟机。
     */
    public static CompilationResult compile(String source, ApiRegistry registry) {
        try {
            if (source == null) {
                throw new ScriptException("脚本源码不能为 null");
            }
            if (source.length() > MAX_SOURCE_LENGTH) {
                throw new ScriptException("脚本源码过长");
            }
            if (registry == null) {
                throw new ScriptException("API 注册表不能为 null");
            }

            Map<String, ApiEntry> snapshot = registry.snapshot();
            List<Token> tokens = new Lexer(source).scan();
            ScriptNode ast = new Parser(tokens).parse();
            Program program = new Compiler(ast, snapshot).compile();
            return new CompilationResult(
                    true, new LanbaiScriptVm(program, snapshot), null
            );
        } catch (Throwable error) {
            return new CompilationResult(false, null, errorText(error));
        }
    }

    public ExecutionResult invokeEvent(String name, ScriptContext ctx) {
        Object eventValue = ctx == null
                ? null
                : (ctx.target != null ? ctx.target : ctx.source);
        return invokeEvent(
                name, ctx, eventValue,
                DEFAULT_INSTRUCTION_BUDGET, DEFAULT_MAX_CALL_DEPTH
        );
    }

    public ExecutionResult invokeEvent(
            String name, ScriptContext ctx, Object eventValue
    ) {
        return invokeEvent(
                name, ctx, eventValue,
                DEFAULT_INSTRUCTION_BUDGET, DEFAULT_MAX_CALL_DEPTH
        );
    }

    /**
     * 每次调用创建独立执行器；初始化函数与事件函数共享同一份预算。
     * 运行时错误、API 异常等均转换为 ExecutionResult。
     */
    public ExecutionResult invokeEvent(
            String name,
            ScriptContext ctx,
            Object eventValue,
            long instructionBudget,
            int maxCallDepth
    ) {
        Vm vm = null;
        VmBudget budget = null;
        try {
            if (name == null || ctx == null || ctx.state == null) {
                throw new ScriptException("事件名、上下文和 state Map 不能为 null");
            }
            budget = new VmBudget(instructionBudget, maxCallDepth);

            // 世界操作必须在 Minecraft 服务器线程执行。
            if (ctx.level != null && !ctx.level.getServer().isSameThread()) {
                throw new ScriptException("脚本必须在服务器主线程执行");
            }

            Integer functionIndex = program.eventFunctions.get(name);
            if (functionIndex == null) {
                // 没有对应处理器的事件是正常的空操作。
                return new ExecutionResult(true, null, null, 0);
            }

            validateState(ctx.state);
            validateValue(eventValue);

            vm = new Vm(program, apis, ctx, budget);
            vm.execute(program.initializerFunction, Collections.emptyList());
            Object value = vm.execute(
                    functionIndex, Collections.singletonList(eventValue)
            );
            return new ExecutionResult(true, value, null, budget.executed());
        } catch (Throwable error) {
            String location = vm == null ? "" : vm.location();
            return new ExecutionResult(
                    false, null, errorText(error) + location,
                    budget == null ? 0 : budget.executed()
            );
        }
    }

    public record CompilationResult(
            boolean success, LanbaiScriptVm vm, String error
    ) {
    }

    public record ExecutionResult(
            boolean success, Object value, String error, long instructions
    ) {
    }

    public static final class ScriptContext {
        public final ServerLevel level;
        public final Entity source;
        public final Entity target;
        public final Map<String, Object> state;
        /** 事件上下文：damage / block_x / block_y / block_z / item_id / fall_distance / sneaking / on_ground */
        public final Map<String, Object> event;

        /**
         * 纯计算脚本可以使用 null level；涉及世界的 API 会检查它。
         * 持久化 Map 由调用者保存，同一份 Map 应仅在服务器线程使用。
         */
        public ScriptContext(
                ServerLevel level,
                Entity source,
                Entity target,
                Map<String, Object> state
        ) {
            this(level, source, target, state, new HashMap<>());
        }

        public ScriptContext(
                ServerLevel level,
                Entity source,
                Entity target,
                Map<String, Object> state,
                Map<String, Object> event
        ) {
            this.level = level;
            this.source = source;
            this.target = target;
            this.state = state;
            this.event = event == null ? new HashMap<>() : event;
        }
    }

    public static final class ScriptException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public ScriptException(String message) {
            super(message, null, false, false);
        }
    }

    public static final class VmBudget {
        private final long instructionLimit;
        private final int maxCallDepth;
        private long remaining;
        private int callDepth;

        public VmBudget(long instructionLimit, int maxCallDepth) {
            if (instructionLimit <= 0) {
                throw new ScriptException("指令预算必须大于 0");
            }
            if (maxCallDepth <= 0 || maxCallDepth > 1_024) {
                throw new ScriptException("调用深度上限必须在 1..1024 之间");
            }
            this.instructionLimit = instructionLimit;
            this.remaining = instructionLimit;
            this.maxCallDepth = maxCallDepth;
        }

        public void consume() {
            if (remaining == 0) {
                throw new ScriptException("指令预算耗尽");
            }
            remaining--;
        }

        public void enterCall() {
            if (callDepth >= maxCallDepth) {
                throw new ScriptException("超过函数调用深度上限");
            }
            callDepth++;
        }

        public void leaveCall() {
            if (callDepth <= 0) {
                throw new ScriptException("调用栈损坏");
            }
            callDepth--;
        }

        public long remaining() {
            return remaining;
        }

        public long executed() {
            return instructionLimit - remaining;
        }
    }

    @FunctionalInterface
    public interface ApiFunction {
        Object invoke(ScriptContext ctx, List<Object> args) throws Exception;
    }

    private record ApiEntry(int arity, ApiFunction function) {
    }

    public static final class ApiRegistry {
        private final Map<String, ApiEntry> entries = new LinkedHashMap<>();

        /**
         * 注册固定参数个数的 API；名称可以包含点，例如 entity.health。
         * 重名注册会替换旧实现，但不影响已经编译的脚本。
         */
        public synchronized void register(
                String name, int arity, ApiFunction fn
        ) {
            if (!validApiName(name)) {
                throw new ScriptException("非法 API 名称");
            }
            if (arity < 0 || arity > MAX_PARAMETERS) {
                throw new ScriptException("API 参数数量超出范围");
            }
            if (fn == null) {
                throw new ScriptException("API 实现不能为 null");
            }
            entries.put(name, new ApiEntry(arity, fn));
        }

        private synchronized Map<String, ApiEntry> snapshot() {
            return Collections.unmodifiableMap(new LinkedHashMap<>(entries));
        }

        private static boolean validApiName(String name) {
            if (name == null || name.isEmpty()) {
                return false;
            }
            String[] parts = name.split("\\.", -1);
            for (String part : parts) {
                if (part.isEmpty()
                        || !Character.isJavaIdentifierStart(part.charAt(0))
                        || Lexer.KEYWORDS.containsKey(part)) {
                    return false;
                }
                for (int i = 1; i < part.length(); i++) {
                    if (!Character.isJavaIdentifierPart(part.charAt(i))) {
                        return false;
                    }
                }
            }
            return true;
        }
    }

    public static ApiRegistry createDefaultApiRegistry() {
        ApiRegistry registry = new ApiRegistry();

        registry.register("len", 1, (ctx, args) -> {
            Object value = args.get(0);
            if (value instanceof String string) {
                return (double) string.length();
            }
            if (value instanceof List<?> list) {
                return (double) list.size();
            }
            throw new ScriptException("len 需要字符串或列表");
        });

        registry.register("push", 2, (ctx, args) -> {
            List<Object> list = requireList(args.get(0));
            Object value = args.get(1);
            if (list.size() >= MAX_LIST_SIZE) {
                throw new ScriptException("列表长度超限");
            }
            ensureCanInsert(list, value);
            list.add(value);
            return (double) list.size();
        });

        registry.register("pop", 1, (ctx, args) -> {
            List<Object> list = requireList(args.get(0));
            if (list.isEmpty()) {
                throw new ScriptException("不能对空列表执行 pop");
            }
            return list.remove(list.size() - 1);
        });

        registry.register("str", 1, (ctx, args) -> stringify(args.get(0)));
        registry.register("number", 1, (ctx, args) -> {
            Object value = args.get(0);
            if (value instanceof Double) {
                return value;
            }
            if (value instanceof String string) {
                try {
                    return checkedNumber(Double.parseDouble(string));
                } catch (NumberFormatException error) {
                    throw new ScriptException("字符串不能转换为数字");
                }
            }
            throw new ScriptException("number 需要数字或字符串");
        });

        registry.register("type", 1, (ctx, args) -> typeName(args.get(0)));
        registry.register("floor", 1,
                (ctx, args) -> Math.floor(requireNumber(args.get(0))));
        registry.register("ceil", 1,
                (ctx, args) -> Math.ceil(requireNumber(args.get(0))));
        registry.register("abs", 1,
                (ctx, args) -> Math.abs(requireNumber(args.get(0))));
        registry.register("min", 2, (ctx, args) -> Math.min(
                requireNumber(args.get(0)), requireNumber(args.get(1))
        ));
        registry.register("max", 2, (ctx, args) -> Math.max(
                requireNumber(args.get(0)), requireNumber(args.get(1))
        ));

        registry.register("source", 0, (ctx, args) -> ctx.source);
        registry.register("target", 0, (ctx, args) -> ctx.target);

        registry.register("math.sin", 1, (ctx, args) -> {
            Object v = args.get(0);
            if (!(v instanceof Number n)) throw new ScriptException("math.sin 需要数字");
            return Math.sin(n.doubleValue());
        });

        registry.register("math.cos", 1, (ctx, args) -> {
            Object v = args.get(0);
            if (!(v instanceof Number n)) throw new ScriptException("math.cos 需要数字");
            return Math.cos(n.doubleValue());
        });

        registry.register("math.tan", 1, (ctx, args) -> {
            Object v = args.get(0);
            if (!(v instanceof Number n)) throw new ScriptException("math.tan 需要数字");
            return Math.tan(n.doubleValue());
        });

        registry.register("math.atan2", 2, (ctx, args) -> {
            Object a = args.get(0);
            Object b = args.get(1);
            if (!(a instanceof Number x) || !(b instanceof Number y)) {
                throw new ScriptException("math.atan2 需要数字");
            }
            return Math.atan2(x.doubleValue(), y.doubleValue());
        });

        registry.register("math.abs", 1, (ctx, args) -> {
            Object v = args.get(0);
            if (!(v instanceof Number n)) throw new ScriptException("math.abs 需要数字");
            return Math.abs(n.doubleValue());
        });

        registry.register("math.sqrt", 1, (ctx, args) -> {
            Object v = args.get(0);
            if (!(v instanceof Number n)) throw new ScriptException("math.sqrt 需要数字");
            return Math.sqrt(Math.max(0.0, n.doubleValue()));
        });

        registry.register("math.pow", 2, (ctx, args) -> {
            Object a = args.get(0);
            Object b = args.get(1);
            if (!(a instanceof Number x) || !(b instanceof Number y)) {
                throw new ScriptException("math.pow 需要数字");
            }
            return Math.pow(x.doubleValue(), y.doubleValue());
        });

        registry.register("print", 1, (ctx, args) -> {
            String message = stringify(args.get(0));
            if (ctx.source instanceof net.minecraft.server.level.ServerPlayer player) {
                player.sendSystemMessage(Component.literal(message));
            } else {
                System.getLogger("LanBaiScript").log(System.Logger.Level.INFO, message);
            }
            return null;
        });

        registry.register("entity.health", 1,
                (ctx, args) -> (double) requireLiving(args.get(0)).getHealth());

        registry.register("entity.heal", 2, (ctx, args) -> {
            LivingEntity entity = requireLiving(args.get(0));
            requireEntityLevel(ctx, entity);
            entity.heal(requireNonNegativeFloat(args.get(1)));
            return null;
        });

        registry.register("entity.damage", 2, (ctx, args) -> {
            LivingEntity entity = requireLiving(args.get(0));
            requireEntityLevel(ctx, entity);
            float amount = requireNonNegativeFloat(args.get(1));
            return entity.hurt(entity.damageSources().generic(), amount);
        });

        registry.register("entity.position", 1, (ctx, args) -> {
            Entity entity = requireEntity(args.get(0));
            Vec3 position = entity.position();
            List<Object> result = new ArrayList<>(3);
            result.add(position.x);
            result.add(position.y);
            result.add(position.z);
            return result;
        });

        registry.register("entity.teleport", 4, (ctx, args) -> {
            Entity entity = requireEntity(args.get(0));
            requireEntityLevel(ctx, entity);
            double x = requireNumber(args.get(1));
            double y = requireNumber(args.get(2));
            double z = requireNumber(args.get(3));
            if (Math.abs(x) > 30_000_000
                    || Math.abs(z) > 30_000_000
                    || Math.abs(y) > 20_000_000) {
                throw new ScriptException("传送坐标超出范围");
            }
            entity.teleportTo(x, y, z);
            return null;
        });

        registry.register("world.is_air", 3, (ctx, args) -> {
            ServerLevel level = requireServerLevel(ctx);
            double x = requireNumber(args.get(0));
            double y = requireNumber(args.get(1));
            double z = requireNumber(args.get(2));
            if (Math.abs(x) > 30_000_000
                    || Math.abs(z) > 30_000_000
                    || Math.abs(y) > 20_000_000) {
                throw new ScriptException("方块坐标超出范围");
            }
            BlockPos position = BlockPos.containing(x, y, z);
            if (!level.hasChunkAt(position)) {
                throw new ScriptException("目标区块尚未加载");
            }
            return level.getBlockState(position).isAir();
        });

        return registry;
    }

    public enum TokenType {
        EOF,
        NUMBER, STRING, IDENTIFIER,
        SCRIPT, VERSION, STATE, ON, FN,
        LET, IF, ELSE, WHILE, RETURN, BREAK, CONTINUE,
        TRUE, FALSE, NULL,
        PLUS, MINUS, STAR, SLASH, PERCENT,
        ASSIGN, EQ_EQ, BANG, BANG_EQ,
        LT, LE, GT, GE, AND_AND, OR_OR,
        LEFT_PAREN, RIGHT_PAREN,
        LEFT_BRACE, RIGHT_BRACE,
        LEFT_BRACKET, RIGHT_BRACKET,
        COMMA, DOT, SEMICOLON
    }

    public record Token(
            TokenType type, String text, Object literal, int line, int column
    ) {
    }

    public static final class Lexer {
        private static final Map<String, TokenType> KEYWORDS = Map.ofEntries(
                Map.entry("script", TokenType.SCRIPT),
                Map.entry("version", TokenType.VERSION),
                Map.entry("state", TokenType.STATE),
                Map.entry("on", TokenType.ON),
                Map.entry("fn", TokenType.FN),
                Map.entry("let", TokenType.LET),
                Map.entry("if", TokenType.IF),
                Map.entry("else", TokenType.ELSE),
                Map.entry("while", TokenType.WHILE),
                Map.entry("return", TokenType.RETURN),
                Map.entry("break", TokenType.BREAK),
                Map.entry("continue", TokenType.CONTINUE),
                Map.entry("true", TokenType.TRUE),
                Map.entry("false", TokenType.FALSE),
                Map.entry("null", TokenType.NULL)
        );

        private final String source;
        private final List<Token> tokens = new ArrayList<>();
        private int position;
        private int line = 1;
        private int column = 1;

        public Lexer(String source) {
            this.source = Objects.requireNonNull(source);
        }

        public List<Token> scan() {
            while (!atEnd()) {
                char c = peek();
                if (Character.isWhitespace(c)) {
                    advance();
                    continue;
                }
                if (c == '/' && peekNext() == '/') {
                    while (!atEnd() && peek() != '\n') {
                        advance();
                    }
                    continue;
                }

                int start = position;
                int startLine = line;
                int startColumn = column;

                if (isDigit(c) || (c == '.' && isDigit(peekNext()))) {
                    number(start, startLine, startColumn);
                    continue;
                }
                if (Character.isJavaIdentifierStart(c)) {
                    identifier(start, startLine, startColumn);
                    continue;
                }
                if (c == '"') {
                    string(start, startLine, startColumn);
                    continue;
                }

                advance();
                TokenType type = switch (c) {
                    case '+' -> TokenType.PLUS;
                    case '-' -> TokenType.MINUS;
                    case '*' -> TokenType.STAR;
                    case '/' -> TokenType.SLASH;
                    case '%' -> TokenType.PERCENT;
                    case '(' -> TokenType.LEFT_PAREN;
                    case ')' -> TokenType.RIGHT_PAREN;
                    case '{' -> TokenType.LEFT_BRACE;
                    case '}' -> TokenType.RIGHT_BRACE;
                    case '[' -> TokenType.LEFT_BRACKET;
                    case ']' -> TokenType.RIGHT_BRACKET;
                    case ',' -> TokenType.COMMA;
                    case '.' -> TokenType.DOT;
                    case ';' -> TokenType.SEMICOLON;
                    case '=' -> match('=') ? TokenType.EQ_EQ : TokenType.ASSIGN;
                    case '!' -> match('=') ? TokenType.BANG_EQ : TokenType.BANG;
                    case '<' -> match('=') ? TokenType.LE : TokenType.LT;
                    case '>' -> match('=') ? TokenType.GE : TokenType.GT;
                    case '&' -> {
                        if (!match('&')) {
                            throw lexicalError("请使用 &&", startLine, startColumn);
                        }
                        yield TokenType.AND_AND;
                    }
                    case '|' -> {
                        if (!match('|')) {
                            throw lexicalError("请使用 ||", startLine, startColumn);
                        }
                        yield TokenType.OR_OR;
                    }
                    default -> throw lexicalError(
                            "无法识别字符: " + c, startLine, startColumn
                    );
                };
                add(type, source.substring(start, position), null,
                        startLine, startColumn);
            }
            add(TokenType.EOF, "", null, line, column);
            return Collections.unmodifiableList(new ArrayList<>(tokens));
        }

        private void identifier(int start, int startLine, int startColumn) {
            advance();
            while (!atEnd() && Character.isJavaIdentifierPart(peek())) {
                advance();
            }
            String text = source.substring(start, position);
            add(KEYWORDS.getOrDefault(text, TokenType.IDENTIFIER),
                    text, null, startLine, startColumn);
        }

        private void number(int start, int startLine, int startColumn) {
            while (isDigit(peek())) {
                advance();
            }
            if (peek() == '.') {
                advance();
                while (isDigit(peek())) {
                    advance();
                }
            }
            if (peek() == 'e' || peek() == 'E') {
                advance();
                if (peek() == '+' || peek() == '-') {
                    advance();
                }
                if (!isDigit(peek())) {
                    throw lexicalError("数字指数缺少数字", startLine, startColumn);
                }
                while (isDigit(peek())) {
                    advance();
                }
            }
            String text = source.substring(start, position);
            try {
                double value = Double.parseDouble(text);
                if (!Double.isFinite(value)) {
                    throw lexicalError("数字超出有限双精度范围", startLine, startColumn);
                }
                add(TokenType.NUMBER, text, value, startLine, startColumn);
            } catch (NumberFormatException error) {
                throw lexicalError("非法数字: " + text, startLine, startColumn);
            }
        }

        private void string(int start, int startLine, int startColumn) {
            advance();
            StringBuilder value = new StringBuilder();
            boolean closed = false;
            while (!atEnd()) {
                char c = advance();
                if (c == '"') {
                    closed = true;
                    break;
                }
                if (c == '\n' || c == '\r') {
                    throw lexicalError("字符串中不能直接换行", startLine, startColumn);
                }
                if (c == '\\') {
                    if (atEnd()) {
                        throw lexicalError("字符串转义未结束", startLine, startColumn);
                    }
                    char escaped = advance();
                    switch (escaped) {
                        case '"' -> value.append('"');
                        case '\\' -> value.append('\\');
                        case 'n' -> value.append('\n');
                        case 'r' -> value.append('\r');
                        case 't' -> value.append('\t');
                        case 'b' -> value.append('\b');
                        case 'f' -> value.append('\f');
                        case 'u' -> {
                            int codePoint = 0;
                            for (int i = 0; i < 4; i++) {
                                if (atEnd()) {
                                    throw lexicalError(
                                            "Unicode 转义需要四位十六进制数字",
                                            startLine, startColumn
                                    );
                                }
                                int digit = Character.digit(advance(), 16);
                                if (digit < 0) {
                                    throw lexicalError(
                                            "非法 Unicode 转义", startLine, startColumn
                                    );
                                }
                                codePoint = codePoint * 16 + digit;
                            }
                            value.append((char) codePoint);
                        }
                        default -> throw lexicalError(
                                "不支持的字符串转义", startLine, startColumn
                        );
                    }
                } else {
                    value.append(c);
                }
                if (value.length() > MAX_STRING_LENGTH) {
                    throw lexicalError("字符串过长", startLine, startColumn);
                }
            }
            if (!closed) {
                throw lexicalError("字符串未闭合", startLine, startColumn);
            }
            add(TokenType.STRING, source.substring(start, position),
                    value.toString(), startLine, startColumn);
        }

        private void add(
                TokenType type, String text, Object literal,
                int tokenLine, int tokenColumn
        ) {
            if (tokens.size() >= MAX_TOKENS) {
                throw new ScriptException("词法单元数量超限");
            }
            tokens.add(new Token(type, text, literal, tokenLine, tokenColumn));
        }

        private boolean atEnd() {
            return position >= source.length();
        }

        private char peek() {
            return atEnd() ? '\0' : source.charAt(position);
        }

        private char peekNext() {
            return position + 1 >= source.length()
                    ? '\0' : source.charAt(position + 1);
        }

        private char advance() {
            char c = source.charAt(position++);
            if (c == '\n') {
                line++;
                column = 1;
            } else {
                column++;
            }
            return c;
        }

        private boolean match(char expected) {
            if (atEnd() || peek() != expected) {
                return false;
            }
            advance();
            return true;
        }

        private static boolean isDigit(char c) {
            return c >= '0' && c <= '9';
        }

        private static ScriptException lexicalError(
                String message, int line, int column
        ) {
            return new ScriptException(
                    "词法错误 " + line + ":" + column + "： " + message
            );
        }
    }

    public sealed interface Expr permits
            LiteralExpr, VariableExpr, UnaryExpr, BinaryExpr,
            CallExpr, ListExpr, IndexExpr {
    }

    public record LiteralExpr(Object value) implements Expr {
    }

    public record VariableExpr(String name) implements Expr {
    }

    public record UnaryExpr(TokenType operator, Expr operand) implements Expr {
    }

    public record BinaryExpr(
            Expr left, TokenType operator, Expr right
    ) implements Expr {
    }

    public record CallExpr(String name, List<Expr> arguments) implements Expr {
        public CallExpr {
            arguments = List.copyOf(arguments);
        }
    }

    public record ListExpr(List<Expr> elements) implements Expr {
        public ListExpr {
            elements = List.copyOf(elements);
        }
    }

    public record IndexExpr(Expr list, Expr index) implements Expr {
    }

    public sealed interface Stmt permits
            BlockStmt, LetStmt, AssignStmt, ExpressionStmt,
            IfStmt, WhileStmt, ReturnStmt, BreakStmt, ContinueStmt {
    }

    public record BlockStmt(List<Stmt> statements) implements Stmt {
        public BlockStmt {
            statements = List.copyOf(statements);
        }
    }

    public record LetStmt(String name, Expr initializer) implements Stmt {
    }

    public record AssignStmt(Expr target, Expr value) implements Stmt {
    }

    public record ExpressionStmt(Expr expression) implements Stmt {
    }

    public record IfStmt(
            Expr condition, Stmt thenBranch, Stmt elseBranch
    ) implements Stmt {
    }

    public record WhileStmt(Expr condition, BlockStmt body) implements Stmt {
    }

    public record ReturnStmt(Expr value) implements Stmt {
    }

    public record BreakStmt() implements Stmt {
    }

    public record ContinueStmt() implements Stmt {
    }

    public record StateDecl(String name, Expr initializer) {
    }

    public record FunctionDecl(
            String name, List<String> parameters, BlockStmt body
    ) {
        public FunctionDecl {
            parameters = List.copyOf(parameters);
        }
    }

    public record EventDecl(String name, String parameter, BlockStmt body) {
    }

    public record ScriptNode(
            String id,
            int version,
            List<StateDecl> states,
            List<FunctionDecl> functions,
            List<EventDecl> events
    ) {
        public ScriptNode {
            states = List.copyOf(states);
            functions = List.copyOf(functions);
            events = List.copyOf(events);
        }
    }

    public static final class Parser {
        private final List<Token> tokens;
        private int position;
        private int depth;

        public Parser(List<Token> tokens) {
            this.tokens = tokens;
        }

        public ScriptNode parse() {
            consume(TokenType.SCRIPT, "脚本必须以 script 开始");
            String id = (String) consume(
                    TokenType.STRING, "script 后需要字符串 ID"
            ).literal();
            consume(TokenType.VERSION, "缺少 version");
            Token version = consume(TokenType.NUMBER, "缺少版本号");
            if (!Double.valueOf(1).equals(version.literal())) {
                throw error(version, "仅支持 version 1");
            }
            match(TokenType.SEMICOLON);

            List<StateDecl> states = new ArrayList<>();
            List<FunctionDecl> functions = new ArrayList<>();
            List<EventDecl> events = new ArrayList<>();

            while (!check(TokenType.EOF)) {
                if (match(TokenType.STATE)) {
                    String name = identifier("state 后需要变量名");
                    consume(TokenType.ASSIGN, "state 声明缺少 =");
                    Expr initializer = expression();
                    match(TokenType.SEMICOLON);
                    states.add(new StateDecl(name, initializer));
                } else if (match(TokenType.FN)) {
                    functions.add(function());
                } else if (match(TokenType.ON)) {
                    events.add(event());
                } else {
                    throw error(peek(), "顶层只允许 state、fn 和 on");
                }
            }
            return new ScriptNode(id, 1, states, functions, events);
        }

        private FunctionDecl function() {
            String name = identifier("fn 后需要函数名");
            consume(TokenType.LEFT_PAREN, "函数名后缺少 (");
            List<String> parameters = new ArrayList<>();
            if (!check(TokenType.RIGHT_PAREN)) {
                do {
                    if (parameters.size() >= MAX_PARAMETERS) {
                        throw error(peek(), "函数参数过多");
                    }
                    parameters.add(identifier("需要参数名"));
                } while (match(TokenType.COMMA));
            }
            consume(TokenType.RIGHT_PAREN, "参数列表缺少 )");
            return new FunctionDecl(name, parameters, block());
        }

        private EventDecl event() {
            Token name = peek();
            if (!match(TokenType.IDENTIFIER, TokenType.STRING)) {
                throw error(peek(), "on 后需要事件名或字符串");
            }
            String eventName = name.type() == TokenType.STRING
                    ? (String) name.literal() : name.text();
            consume(TokenType.LEFT_PAREN, "事件名后缺少 (");
            String parameter = identifier("事件处理器需要一个参数名");
            consume(TokenType.RIGHT_PAREN, "事件处理器仅允许一个参数");
            return new EventDecl(eventName, parameter, block());
        }

        private BlockStmt block() {
            enterDepth();
            try {
                consume(TokenType.LEFT_BRACE, "需要 {");
                List<Stmt> statements = new ArrayList<>();
                while (!check(TokenType.RIGHT_BRACE) && !check(TokenType.EOF)) {
                    statements.add(statement());
                }
                consume(TokenType.RIGHT_BRACE, "代码块缺少 }");
                return new BlockStmt(statements);
            } finally {
                depth--;
            }
        }

        private Stmt statement() {
            if (check(TokenType.LEFT_BRACE)) {
                return block();
            }
            if (match(TokenType.LET)) {
                String name = identifier("let 后需要变量名");
                Expr initializer = match(TokenType.ASSIGN)
                        ? expression() : new LiteralExpr(null);
                consume(TokenType.SEMICOLON, "let 语句缺少 ;");
                return new LetStmt(name, initializer);
            }
            if (match(TokenType.IF)) {
                return ifStatement();
            }
            if (match(TokenType.WHILE)) {
                consume(TokenType.LEFT_PAREN, "while 后缺少 (");
                Expr condition = expression();
                consume(TokenType.RIGHT_PAREN, "while 条件缺少 )");
                return new WhileStmt(condition, block());
            }
            if (match(TokenType.RETURN)) {
                Expr value = check(TokenType.SEMICOLON)
                        ? new LiteralExpr(null) : expression();
                consume(TokenType.SEMICOLON, "return 语句缺少 ;");
                return new ReturnStmt(value);
            }
            if (match(TokenType.BREAK)) {
                consume(TokenType.SEMICOLON, "break 语句缺少 ;");
                return new BreakStmt();
            }
            if (match(TokenType.CONTINUE)) {
                consume(TokenType.SEMICOLON, "continue 语句缺少 ;");
                return new ContinueStmt();
            }

            Expr left = expression();
            if (match(TokenType.ASSIGN)) {
                if (!(left instanceof VariableExpr)
                        && !(left instanceof IndexExpr)) {
                    throw error(previous(), "赋值目标必须是变量或列表下标");
                }
                Expr value = expression();
                consume(TokenType.SEMICOLON, "赋值语句缺少 ;");
                return new AssignStmt(left, value);
            }
            consume(TokenType.SEMICOLON, "表达式语句缺少 ;");
            return new ExpressionStmt(left);
        }

        private IfStmt ifStatement() {
            enterDepth();
            try {
                consume(TokenType.LEFT_PAREN, "if 后缺少 (");
                Expr condition = expression();
                consume(TokenType.RIGHT_PAREN, "if 条件缺少 )");
                Stmt thenBranch = block();
                Stmt elseBranch = null;
                if (match(TokenType.ELSE)) {
                    elseBranch = match(TokenType.IF) ? ifStatement() : block();
                }
                return new IfStmt(condition, thenBranch, elseBranch);
            } finally {
                depth--;
            }
        }

        private Expr expression() {
            return or();
        }

        private Expr or() {
            Expr expr = and();
            while (match(TokenType.OR_OR)) {
                expr = new BinaryExpr(expr, previous().type(), and());
            }
            return expr;
        }

        private Expr and() {
            Expr expr = equality();
            while (match(TokenType.AND_AND)) {
                expr = new BinaryExpr(expr, previous().type(), equality());
            }
            return expr;
        }

        private Expr equality() {
            Expr expr = comparison();
            while (match(TokenType.EQ_EQ, TokenType.BANG_EQ)) {
                TokenType operator = previous().type();
                expr = new BinaryExpr(expr, operator, comparison());
            }
            return expr;
        }

        private Expr comparison() {
            Expr expr = term();
            while (match(TokenType.LT, TokenType.LE, TokenType.GT, TokenType.GE)) {
                TokenType operator = previous().type();
                expr = new BinaryExpr(expr, operator, term());
            }
            return expr;
        }

        private Expr term() {
            Expr expr = factor();
            while (match(TokenType.PLUS, TokenType.MINUS)) {
                TokenType operator = previous().type();
                expr = new BinaryExpr(expr, operator, factor());
            }
            return expr;
        }

        private Expr factor() {
            Expr expr = unary();
            while (match(TokenType.STAR, TokenType.SLASH, TokenType.PERCENT)) {
                TokenType operator = previous().type();
                expr = new BinaryExpr(expr, operator, unary());
            }
            return expr;
        }

        private Expr unary() {
            enterDepth();
            try {
                if (match(TokenType.BANG, TokenType.MINUS, TokenType.PLUS)) {
                    TokenType operator = previous().type();
                    return new UnaryExpr(operator, unary());
                }
                return postfix();
            } finally {
                depth--;
            }
        }

        private Expr postfix() {
            Expr expr = primary();
            while (true) {
                if (match(TokenType.DOT)) {
                    if (!(expr instanceof VariableExpr variable)) {
                        throw error(previous(), "点号仅用于 API 名称");
                    }
                    expr = new VariableExpr(
                            variable.name() + "." + identifier("点号后需要名称")
                    );
                } else if (match(TokenType.LEFT_PAREN)) {
                    if (!(expr instanceof VariableExpr variable)) {
                        throw error(previous(), "仅支持按名称调用函数");
                    }
                    List<Expr> arguments = new ArrayList<>();
                    if (!check(TokenType.RIGHT_PAREN)) {
                        do {
                            if (arguments.size() >= MAX_PARAMETERS) {
                                throw error(peek(), "调用参数过多");
                            }
                            arguments.add(expression());
                        } while (match(TokenType.COMMA));
                    }
                    consume(TokenType.RIGHT_PAREN, "调用缺少 )");
                    expr = new CallExpr(variable.name(), arguments);
                } else if (match(TokenType.LEFT_BRACKET)) {
                    Expr index = expression();
                    consume(TokenType.RIGHT_BRACKET, "下标缺少 ]");
                    expr = new IndexExpr(expr, index);
                } else {
                    break;
                }
            }
            return expr;
        }

        private Expr primary() {
            if (match(TokenType.NUMBER, TokenType.STRING)) {
                return new LiteralExpr(previous().literal());
            }
            if (match(TokenType.TRUE)) {
                return new LiteralExpr(Boolean.TRUE);
            }
            if (match(TokenType.FALSE)) {
                return new LiteralExpr(Boolean.FALSE);
            }
            if (match(TokenType.NULL)) {
                return new LiteralExpr(null);
            }
            if (match(TokenType.IDENTIFIER)) {
                return new VariableExpr(previous().text());
            }
            if (match(TokenType.LEFT_PAREN)) {
                Expr expr = expression();
                consume(TokenType.RIGHT_PAREN, "表达式缺少 )");
                return expr;
            }
            if (match(TokenType.LEFT_BRACKET)) {
                List<Expr> elements = new ArrayList<>();
                if (!check(TokenType.RIGHT_BRACKET)) {
                    do {
                        if (elements.size() >= MAX_LIST_SIZE) {
                            throw error(peek(), "列表字面量过长");
                        }
                        elements.add(expression());
                    } while (match(TokenType.COMMA));
                }
                consume(TokenType.RIGHT_BRACKET, "列表字面量缺少 ]");
                return new ListExpr(elements);
            }
            throw error(peek(), "需要表达式");
        }

        private void enterDepth() {
            if (depth >= MAX_PARSE_DEPTH) {
                throw error(peek(), "语法嵌套过深");
            }
            depth++;
        }

        private String identifier(String message) {
            return consume(TokenType.IDENTIFIER, message).text();
        }

        private Token consume(TokenType type, String message) {
            if (!check(type)) {
                throw error(peek(), message);
            }
            return advance();
        }

        private boolean match(TokenType... types) {
            for (TokenType type : types) {
                if (check(type)) {
                    advance();
                    return true;
                }
            }
            return false;
        }

        private boolean check(TokenType type) {
            return peek().type() == type;
        }

        private Token advance() {
            Token token = peek();
            if (position < tokens.size() - 1) {
                position++;
            }
            return token;
        }

        private Token peek() {
            return tokens.get(position);
        }

        private Token previous() {
            return tokens.get(position - 1);
        }

        private static ScriptException error(Token token, String message) {
            return new ScriptException(
                    "语法错误 " + token.line() + ":" + token.column() + "： " + message
            );
        }
    }

    public enum Op {
        PUSH_CONST,
        LOAD_LOCAL, STORE_LOCAL,
        LOAD_STATE, STORE_STATE, HAS_STATE,
        ADD, SUB, MUL, DIV, MOD, NEG, POS, NOT,
        CMP_LT, CMP_LE, CMP_GT, CMP_GE, CMP_EQ, CMP_NE,
        JUMP, JUMP_IF_FALSE,
        CALL_API, CALL_FUNC, RET, POP,
        MAKE_LIST, GET_INDEX, SET_INDEX
    }

    public record FunctionInfo(
            int index,
            String name,
            int arity,
            int entryPc,
            int endPc,
            int localCount
    ) {
    }

    public static final class Program {
        private final String id;
        private final int version;
        private final int[] code;
        private final List<Object> constants;
        private final List<FunctionInfo> functions;
        private final Map<String, Integer> eventEntrypoints;
        private final Map<String, Integer> eventFunctions;
        private final int initializerFunction;

        private Program(
                String id,
                int version,
                int[] code,
                List<Object> constants,
                List<FunctionInfo> functions,
                Map<String, Integer> eventEntrypoints,
                Map<String, Integer> eventFunctions,
                int initializerFunction
        ) {
            this.id = id;
            this.version = version;
            this.code = code.clone();
            // 常量池允许 null，不能使用 List.copyOf。
            this.constants = Collections.unmodifiableList(new ArrayList<>(constants));
            this.functions = List.copyOf(functions);
            this.eventEntrypoints = Collections.unmodifiableMap(
                    new LinkedHashMap<>(eventEntrypoints)
            );
            this.eventFunctions = Collections.unmodifiableMap(
                    new LinkedHashMap<>(eventFunctions)
            );
            this.initializerFunction = initializerFunction;
        }

        public String id() {
            return id;
        }

        public int version() {
            return version;
        }

        public int[] code() {
            return code.clone();
        }

        public List<Object> constants() {
            return constants;
        }

        public List<FunctionInfo> functions() {
            return functions;
        }

        /**
         * 事件名 -> 函数入口 pc，pc 是 int[] code 的下标。
         */
        public Map<String, Integer> eventEntrypoints() {
            return eventEntrypoints;
        }
    }

    public static final class Compiler {
        private final ScriptNode script;
        private final Map<String, ApiEntry> apis;
        private final List<Integer> code = new ArrayList<>();
        private final List<Object> constants = new ArrayList<>();
        private final Map<Object, Integer> constantIndices = new HashMap<>();
        private final Set<String> stateNames = new HashSet<>();
        private final List<FunctionBuilder> builders = new ArrayList<>();
        private final Map<String, Integer> functionIndices = new LinkedHashMap<>();
        private final Map<String, Integer> eventFunctions = new LinkedHashMap<>();
        private final Deque<Map<String, Integer>> scopes = new ArrayDeque<>();
        private final Deque<LoopInfo> loops = new ArrayDeque<>();

        private FunctionBuilder current;
        private int nextLocal;

        private Compiler(ScriptNode script, Map<String, ApiEntry> apis) {
            this.script = script;
            this.apis = apis;
        }

        public Program compile() {
            for (StateDecl state : script.states()) {
                if (!stateNames.add(state.name())) {
                    fail("重复的 state 变量: " + state.name());
                }
            }
            if (stateNames.size() > MAX_STATE_ENTRIES) {
                fail("state 声明过多");
            }

            // 先建立所有函数签名，再生成函数体，支持前向调用和相互递归。
            addBuilder("<state:init>", Collections.emptyList(), null);
            for (FunctionDecl function : script.functions()) {
                if (functionIndices.containsKey(function.name())) {
                    fail("重复的函数: " + function.name());
                }
                if (apis.containsKey(function.name())) {
                    fail("函数名与 API 冲突: " + function.name());
                }
                int index = addBuilder(
                        function.name(), function.parameters(), function.body()
                );
                functionIndices.put(function.name(), index);
            }
            for (EventDecl event : script.events()) {
                if (eventFunctions.containsKey(event.name())) {
                    fail("重复的事件处理器: " + event.name());
                }
                int index = addBuilder(
                        "<event:" + event.name() + ">",
                        Collections.singletonList(event.parameter()),
                        event.body()
                );
                eventFunctions.put(event.name(), index);
            }

            begin(builders.get(0));
            for (StateDecl state : script.states()) {
                int name = constant(state.name());
                emit(Op.HAS_STATE, name);
                int initialize = jump(Op.JUMP_IF_FALSE);
                int skip = jump(Op.JUMP);
                patch(initialize, code.size());
                compileExpression(state.initializer());
                emit(Op.STORE_STATE, name);
                patch(skip, code.size());
            }
            finish();

            for (int i = 1; i < builders.size(); i++) {
                FunctionBuilder builder = builders.get(i);
                begin(builder);
                compileBlock(builder.body, false);
                finish();
            }

            List<FunctionInfo> functions = new ArrayList<>(builders.size());
            for (FunctionBuilder builder : builders) {
                functions.add(new FunctionInfo(
                        builder.index, builder.name, builder.parameters.size(),
                        builder.entryPc, builder.endPc, builder.localCount
                ));
            }
            Map<String, Integer> eventEntrypoints = new LinkedHashMap<>();
            for (Map.Entry<String, Integer> entry : eventFunctions.entrySet()) {
                eventEntrypoints.put(
                        entry.getKey(), functions.get(entry.getValue()).entryPc()
                );
            }
            int[] bytecode = new int[code.size()];
            for (int i = 0; i < code.size(); i++) {
                bytecode[i] = code.get(i);
            }
            return new Program(
                    script.id(), script.version(), bytecode, constants,
                    functions, eventEntrypoints, eventFunctions, 0
            );
        }

        private int addBuilder(
                String name, List<String> parameters, BlockStmt body
        ) {
            if (builders.size() >= MAX_FUNCTIONS) {
                fail("函数数量超限");
            }
            if (parameters.size() > MAX_PARAMETERS) {
                fail("函数参数过多");
            }
            int index = builders.size();
            builders.add(new FunctionBuilder(index, name, parameters, body));
            return index;
        }

        private void begin(FunctionBuilder builder) {
            current = builder;
            nextLocal = 0;
            scopes.clear();
            loops.clear();
            scopes.push(new LinkedHashMap<>());
            builder.entryPc = code.size();
            for (String parameter : builder.parameters) {
                declare(parameter);
            }
        }

        private void finish() {
            // 没有显式 return 的函数返回 null。
            emit(Op.PUSH_CONST, constant(null));
            emit(Op.RET);
            current.localCount = nextLocal;
            current.endPc = code.size();
            scopes.clear();
            loops.clear();
        }

        private void compileBlock(BlockStmt block, boolean nestedScope) {
            if (nestedScope) {
                scopes.push(new LinkedHashMap<>());
            }
            try {
                for (Stmt statement : block.statements()) {
                    compileStatement(statement);
                }
            } finally {
                if (nestedScope) {
                    scopes.pop();
                }
            }
        }

        private void compileStatement(Stmt statement) {
            if (statement instanceof BlockStmt block) {
                compileBlock(block, true);
            } else if (statement instanceof LetStmt let) {
                // 初始化表达式先解析外层变量，随后才引入新绑定。
                compileExpression(let.initializer());
                emit(Op.STORE_LOCAL, declare(let.name()));
            } else if (statement instanceof AssignStmt assign) {
                if (assign.target() instanceof VariableExpr variable) {
                    compileExpression(assign.value());
                    storeVariable(variable.name());
                } else if (assign.target() instanceof IndexExpr index) {
                    compileExpression(index.list());
                    compileExpression(index.index());
                    compileExpression(assign.value());
                    emit(Op.SET_INDEX);
                } else {
                    fail("非法赋值目标");
                }
            } else if (statement instanceof ExpressionStmt expression) {
                compileExpression(expression.expression());
                emit(Op.POP);
            } else if (statement instanceof IfStmt conditional) {
                compileExpression(conditional.condition());
                int falseJump = jump(Op.JUMP_IF_FALSE);
                compileStatement(conditional.thenBranch());
                if (conditional.elseBranch() == null) {
                    patch(falseJump, code.size());
                } else {
                    int endJump = jump(Op.JUMP);
                    patch(falseJump, code.size());
                    compileStatement(conditional.elseBranch());
                    patch(endJump, code.size());
                }
            } else if (statement instanceof WhileStmt loop) {
                int conditionPc = code.size();
                compileExpression(loop.condition());
                int exit = jump(Op.JUMP_IF_FALSE);
                LoopInfo info = new LoopInfo(conditionPc);
                loops.push(info);
                compileBlock(loop.body(), true);
                emit(Op.JUMP, conditionPc);
                int end = code.size();
                patch(exit, end);
                for (int patch : info.breakPatches) {
                    patch(patch, end);
                }
                loops.pop();
            } else if (statement instanceof ReturnStmt ret) {
                compileExpression(ret.value());
                emit(Op.RET);
            } else if (statement instanceof BreakStmt) {
                if (loops.isEmpty()) {
                    fail("break 只能出现在 while 内");
                }
                loops.peek().breakPatches.add(jump(Op.JUMP));
            } else if (statement instanceof ContinueStmt) {
                if (loops.isEmpty()) {
                    fail("continue 只能出现在 while 内");
                }
                emit(Op.JUMP, loops.peek().conditionPc);
            } else {
                fail("无法编译的语句");
            }
        }

        private void compileExpression(Expr expression) {
            if (expression instanceof LiteralExpr literal) {
                emit(Op.PUSH_CONST, constant(literal.value()));
            } else if (expression instanceof VariableExpr variable) {
                loadVariable(variable.name());
            } else if (expression instanceof UnaryExpr unary) {
                compileExpression(unary.operand());
                emit(switch (unary.operator()) {
                    case MINUS -> Op.NEG;
                    case PLUS -> Op.POS;
                    case BANG -> Op.NOT;
                    default -> throw new ScriptException("非法一元运算符");
                });
            } else if (expression instanceof BinaryExpr binary) {
                compileBinary(binary);
            } else if (expression instanceof CallExpr call) {
                Integer functionIndex = functionIndices.get(call.name());
                ApiEntry api = apis.get(call.name());
                int arity;
                if (functionIndex != null) {
                    arity = builders.get(functionIndex).parameters.size();
                } else if (api != null) {
                    arity = api.arity();
                } else {
                    throw new ScriptException("编译错误：未知函数/API: " + call.name());
                }
                if (call.arguments().size() != arity) {
                    fail(call.name() + " 需要 " + arity + " 个参数");
                }
                for (Expr argument : call.arguments()) {
                    compileExpression(argument);
                }
                if (functionIndex != null) {
                    emit(Op.CALL_FUNC, functionIndex, arity);
                } else {
                    emit(Op.CALL_API, constant(call.name()), arity);
                }
            } else if (expression instanceof ListExpr list) {
                for (Expr element : list.elements()) {
                    compileExpression(element);
                }
                emit(Op.MAKE_LIST, list.elements().size());
            } else if (expression instanceof IndexExpr index) {
                compileExpression(index.list());
                compileExpression(index.index());
                emit(Op.GET_INDEX);
            } else {
                fail("无法编译的表达式");
            }
        }

        private void compileBinary(BinaryExpr binary) {
            // 使用跳转实现短路求值，并严格检查逻辑操作数的 Boolean 类型。
            if (binary.operator() == TokenType.AND_AND) {
                compileExpression(binary.left());
                int falseJump = jump(Op.JUMP_IF_FALSE);
                compileExpression(binary.right());
                emit(Op.NOT);
                emit(Op.NOT);
                int end = jump(Op.JUMP);
                patch(falseJump, code.size());
                emit(Op.PUSH_CONST, constant(Boolean.FALSE));
                patch(end, code.size());
                return;
            }
            if (binary.operator() == TokenType.OR_OR) {
                compileExpression(binary.left());
                int rightJump = jump(Op.JUMP_IF_FALSE);
                emit(Op.PUSH_CONST, constant(Boolean.TRUE));
                int end = jump(Op.JUMP);
                patch(rightJump, code.size());
                compileExpression(binary.right());
                emit(Op.NOT);
                emit(Op.NOT);
                patch(end, code.size());
                return;
            }

            compileExpression(binary.left());
            compileExpression(binary.right());
            emit(switch (binary.operator()) {
                case PLUS -> Op.ADD;
                case MINUS -> Op.SUB;
                case STAR -> Op.MUL;
                case SLASH -> Op.DIV;
                case PERCENT -> Op.MOD;
                case LT -> Op.CMP_LT;
                case LE -> Op.CMP_LE;
                case GT -> Op.CMP_GT;
                case GE -> Op.CMP_GE;
                case EQ_EQ -> Op.CMP_EQ;
                case BANG_EQ -> Op.CMP_NE;
                default -> throw new ScriptException("非法二元运算符");
            });
        }

        private int declare(String name) {
            Map<String, Integer> scope = scopes.peek();
            if (scope.containsKey(name)) {
                fail("同一作用域重复声明局部变量: " + name);
            }
            if (nextLocal >= MAX_LOCALS) {
                fail("函数局部变量过多");
            }
            int slot = nextLocal++;
            scope.put(name, slot);
            return slot;
        }

        private Integer findLocal(String name) {
            for (Map<String, Integer> scope : scopes) {
                Integer slot = scope.get(name);
                if (slot != null) {
                    return slot;
                }
            }
            return null;
        }

        private void loadVariable(String name) {
            Integer slot = findLocal(name);
            if (slot != null) {
                emit(Op.LOAD_LOCAL, slot);
            } else if (stateNames.contains(name)) {
                emit(Op.LOAD_STATE, constant(name));
            } else {
                fail("未声明的变量: " + name);
            }
        }

        private void storeVariable(String name) {
            Integer slot = findLocal(name);
            if (slot != null) {
                emit(Op.STORE_LOCAL, slot);
            } else if (stateNames.contains(name)) {
                emit(Op.STORE_STATE, constant(name));
            } else {
                fail("不能给未声明的变量赋值: " + name);
            }
        }

        private int constant(Object value) {
            Integer existing = constantIndices.get(value);
            if (existing != null) {
                return existing;
            }
            int index = constants.size();
            constants.add(value);
            constantIndices.put(value, index);
            return index;
        }

        private void emit(Op op, int... operands) {
            if (code.size() + 1L + operands.length > MAX_CODE_WORDS) {
                fail("字节码长度超限");
            }
            code.add(op.ordinal());
            for (int operand : operands) {
                code.add(operand);
            }
        }

        private int jump(Op op) {
            emit(op, -1);
            return code.size() - 1;
        }

        private void patch(int operandPc, int targetPc) {
            code.set(operandPc, targetPc);
        }

        private static void fail(String message) {
            throw new ScriptException("编译错误： " + message);
        }

        private static final class FunctionBuilder {
            final int index;
            final String name;
            final List<String> parameters;
            final BlockStmt body;
            int entryPc;
            int endPc;
            int localCount;

            FunctionBuilder(
                    int index, String name,
                    List<String> parameters, BlockStmt body
            ) {
                this.index = index;
                this.name = name;
                this.parameters = List.copyOf(parameters);
                this.body = body;
            }
        }

        private static final class LoopInfo {
            final int conditionPc;
            final List<Integer> breakPatches = new ArrayList<>();

            LoopInfo(int conditionPc) {
                this.conditionPc = conditionPc;
            }
        }
    }

    public static final class Vm {
        private static final Op[] OPS = Op.values();

        private final Program program;
        private final Map<String, ApiEntry> apis;
        private final ScriptContext ctx;
        private final VmBudget budget;
        private final Deque<Frame> callers = new ArrayDeque<>();

        private Object[] stack = new Object[128];
        private int sp;
        private Frame current;
        private int lastInstructionPc = -1;

        private Vm(
                Program program,
                Map<String, ApiEntry> apis,
                ScriptContext ctx,
                VmBudget budget
        ) {
            this.program = program;
            this.apis = apis;
            this.ctx = ctx;
            this.budget = budget;
        }

        /**
         * DSL 递归使用显式调用帧，不使用 Java 方法递归。
         */
        private Object execute(int functionIndex, List<Object> arguments)
                throws Exception {
            if (current != null || sp != 0 || !callers.isEmpty()) {
                throw new ScriptException("执行器状态异常");
            }
            for (Object argument : arguments) {
                push(argument);
            }
            callFunction(functionIndex, arguments.size());

            while (current != null) {
                lastInstructionPc = current.pc;
                budget.consume();

                int opcode = readWord();
                if (opcode < 0 || opcode >= OPS.length) {
                    throw new ScriptException("非法操作码");
                }

                switch (OPS[opcode]) {
                    case PUSH_CONST -> push(readConstant());
                    case LOAD_LOCAL -> {
                        int slot = readLocalSlot();
                        push(current.locals[slot]);
                    }
                    case STORE_LOCAL -> {
                        int slot = readLocalSlot();
                        current.locals[slot] = pop();
                    }
                    case LOAD_STATE -> {
                        String name = readName();
                        Object value = ctx.state.get(name);
                        requireValueType(value);
                        push(value);
                    }
                    case STORE_STATE -> {
                        String name = readName();
                        Object value = pop();
                        if (!ctx.state.containsKey(name)
                                && ctx.state.size() >= MAX_STATE_ENTRIES) {
                            throw new ScriptException("state Map 条目数量超限");
                        }
                        ctx.state.put(name, value);
                    }
                    case HAS_STATE -> push(ctx.state.containsKey(readName()));
                    case ADD -> {
                        Object right = pop();
                        Object left = pop();
                        if (left instanceof String || right instanceof String) {
                            String a = stringify(left);
                            String b = stringify(right);
                            if ((long) a.length() + b.length() > MAX_STRING_LENGTH) {
                                throw new ScriptException("字符串拼接结果过长");
                            }
                            push(a + b);
                        } else {
                            push(checkedNumber(
                                    requireNumber(left) + requireNumber(right)
                            ));
                        }
                    }
                    case SUB -> {
                        double right = requireNumber(pop());
                        double left = requireNumber(pop());
                        push(checkedNumber(left - right));
                    }
                    case MUL -> {
                        double right = requireNumber(pop());
                        double left = requireNumber(pop());
                        push(checkedNumber(left * right));
                    }
                    case DIV -> {
                        double right = requireNumber(pop());
                        double left = requireNumber(pop());
                        if (right == 0) {
                            throw new ScriptException("除数不能为 0");
                        }
                        push(checkedNumber(left / right));
                    }
                    case MOD -> {
                        double right = requireNumber(pop());
                        double left = requireNumber(pop());
                        if (right == 0) {
                            throw new ScriptException("取模的除数不能为 0");
                        }
                        push(checkedNumber(left % right));
                    }
                    case NEG -> push(checkedNumber(-requireNumber(pop())));
                    case POS -> push(requireNumber(pop()));
                    case NOT -> push(!requireBoolean(pop()));
                    case CMP_LT -> {
                        double right = requireNumber(pop());
                        double left = requireNumber(pop());
                        push(left < right);
                    }
                    case CMP_LE -> {
                        double right = requireNumber(pop());
                        double left = requireNumber(pop());
                        push(left <= right);
                    }
                    case CMP_GT -> {
                        double right = requireNumber(pop());
                        double left = requireNumber(pop());
                        push(left > right);
                    }
                    case CMP_GE -> {
                        double right = requireNumber(pop());
                        double left = requireNumber(pop());
                        push(left >= right);
                    }
                    case CMP_EQ -> {
                        Object right = pop();
                        Object left = pop();
                        push(valuesEqual(left, right));
                    }
                    case CMP_NE -> {
                        Object right = pop();
                        Object left = pop();
                        push(!valuesEqual(left, right));
                    }
                    case JUMP -> jumpTo(readWord());
                    case JUMP_IF_FALSE -> {
                        int target = readWord();
                        if (!requireBoolean(pop())) {
                            jumpTo(target);
                        }
                    }
                    case CALL_API -> {
                        String name = readName();
                        int argc = readWord();
                        ApiEntry entry = apis.get(name);
                        if (entry == null || argc != entry.arity()) {
                            throw new ScriptException("API 签名不匹配: " + name);
                        }
                        List<Object> args = takeArguments(argc);
                        Object result = entry.function().invoke(
                                ctx, Collections.unmodifiableList(args)
                        );
                        validateValue(result);
                        push(result);
                    }
                    case CALL_FUNC -> {
                        int target = readWord();
                        int argc = readWord();
                        callFunction(target, argc);
                    }
                    case RET -> {
                        Object result = pop();
                        int base = current.stackBase;
                        clearTo(base);
                        budget.leaveCall();
                        if (callers.isEmpty()) {
                            current = null;
                            return result;
                        }
                        current = callers.pop();
                        push(result);
                    }
                    case POP -> pop();
                    case MAKE_LIST -> {
                        int count = readWord();
                        if (count < 0 || count > MAX_LIST_SIZE) {
                            throw new ScriptException("非法列表长度");
                        }
                        push(takeArguments(count));
                    }
                    case GET_INDEX -> {
                        Object index = pop();
                        List<Object> list = requireList(pop());
                        push(list.get(requireIndex(index, list.size())));
                    }
                    case SET_INDEX -> {
                        Object value = pop();
                        Object index = pop();
                        List<Object> list = requireList(pop());
                        int position = requireIndex(index, list.size());
                        ensureCanInsert(list, value);
                        list.set(position, value);
                    }
                }
            }
            throw new ScriptException("函数未正常返回");
        }

        private void callFunction(int functionIndex, int argc) {
            if (functionIndex < 0 || functionIndex >= program.functions.size()) {
                throw new ScriptException("非法函数编号");
            }
            FunctionInfo function = program.functions.get(functionIndex);
            if (argc != function.arity()) {
                throw new ScriptException("函数参数数量不匹配: " + function.name());
            }
            int callerBase = current == null ? 0 : current.stackBase;
            if (argc < 0 || sp - callerBase < argc) {
                throw new ScriptException("函数调用缺少参数");
            }

            budget.enterCall();
            int base = sp - argc;
            Object[] locals = new Object[function.localCount()];
            System.arraycopy(stack, base, locals, 0, argc);
            clearTo(base);
            if (current != null) {
                callers.push(current);
            }
            current = new Frame(function, locals, base);
        }

        private List<Object> takeArguments(int count) {
            int base = current == null ? 0 : current.stackBase;
            if (count < 0 || sp - base < count) {
                throw new ScriptException("操作数栈参数不足");
            }
            int start = sp - count;
            List<Object> args = new ArrayList<>(count);
            for (int i = start; i < sp; i++) {
                args.add(stack[i]);
            }
            clearTo(start);
            return args;
        }

        private int readWord() {
            if (current.pc < current.function.entryPc()
                    || current.pc >= current.function.endPc()) {
                throw new ScriptException("程序计数器越界");
            }
            return program.code[current.pc++];
        }

        private Object readConstant() {
            int index = readWord();
            if (index < 0 || index >= program.constants.size()) {
                throw new ScriptException("常量索引越界");
            }
            return program.constants.get(index);
        }

        private String readName() {
            Object value = readConstant();
            if (!(value instanceof String name)) {
                throw new ScriptException("名称常量类型错误");
            }
            return name;
        }

        private int readLocalSlot() {
            int slot = readWord();
            if (slot < 0 || slot >= current.locals.length) {
                throw new ScriptException("局部变量索引越界");
            }
            return slot;
        }

        private void jumpTo(int target) {
            if (target < current.function.entryPc()
                    || target >= current.function.endPc()) {
                throw new ScriptException("跳转目标越界");
            }
            current.pc = target;
        }

        private void push(Object value) {
            if (sp >= MAX_OPERAND_STACK) {
                throw new ScriptException("操作数栈超过容量上限");
            }
            if (sp == stack.length) {
                int capacity = Math.min(MAX_OPERAND_STACK, stack.length * 2);
                Object[] expanded = new Object[capacity];
                System.arraycopy(stack, 0, expanded, 0, sp);
                stack = expanded;
            }
            stack[sp++] = value;
        }

        private Object pop() {
            int base = current == null ? 0 : current.stackBase;
            if (sp <= base) {
                throw new ScriptException("操作数栈下溢");
            }
            Object value = stack[--sp];
            stack[sp] = null;
            return value;
        }

        private void clearTo(int target) {
            if (target < 0 || target > sp) {
                throw new ScriptException("非法操作数栈位置");
            }
            while (sp > target) {
                stack[--sp] = null;
            }
        }

        private String location() {
            if (current == null) {
                return "";
            }
            return " [script=" + program.id
                    + ", function=" + current.function.name()
                    + ", pc=" + lastInstructionPc + "]";
        }

        private static final class Frame {
            final FunctionInfo function;
            final Object[] locals;
            final int stackBase;
            int pc;

            Frame(FunctionInfo function, Object[] locals, int stackBase) {
                this.function = function;
                this.locals = locals;
                this.stackBase = stackBase;
                this.pc = function.entryPc();
            }
        }
    }

    private static boolean valuesEqual(Object left, Object right) {
        if (left instanceof Double a && right instanceof Double b) {
            return a.doubleValue() == b.doubleValue();
        }
        if (left instanceof List<?> || right instanceof List<?>
                || left instanceof Entity || right instanceof Entity) {
            return left == right;
        }
        return Objects.equals(left, right);
    }

    private static double requireNumber(Object value) {
        if (!(value instanceof Double number) || !Double.isFinite(number)) {
            throw new ScriptException("需要有限的 Double 数字，实际为 " + typeName(value));
        }
        return number;
    }

    private static Double checkedNumber(double value) {
        if (!Double.isFinite(value)) {
            throw new ScriptException("数字运算产生非有限结果");
        }
        return value;
    }

    private static boolean requireBoolean(Object value) {
        if (!(value instanceof Boolean bool)) {
            throw new ScriptException("条件需要 Boolean，实际为 " + typeName(value));
        }
        return bool;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> requireList(Object value) {
        if (!(value instanceof List<?> list)) {
            throw new ScriptException("需要 List，实际为 " + typeName(value));
        }
        if (list.size() > MAX_LIST_SIZE) {
            throw new ScriptException("列表长度超限");
        }
        return (List<Object>) list;
    }

    private static int requireIndex(Object value, int size) {
        double index = requireNumber(value);
        if (index != Math.floor(index) || index < 0 || index >= size) {
            throw new ScriptException("列表下标越界或不是非负整数: " + index);
        }
        return (int) index;
    }

    private static Entity requireEntity(Object value) {
        if (!(value instanceof Entity entity)) {
            throw new ScriptException("需要 Entity");
        }
        return entity;
    }

    private static LivingEntity requireLiving(Object value) {
        if (!(value instanceof LivingEntity entity)) {
            throw new ScriptException("需要 LivingEntity");
        }
        return entity;
    }

    private static ServerLevel requireServerLevel(ScriptContext ctx) {
        if (ctx.level == null) {
            throw new ScriptException("当前 API 需要 ServerLevel");
        }
        if (!ctx.level.getServer().isSameThread()) {
            throw new ScriptException("世界 API 必须在服务器主线程执行");
        }
        return ctx.level;
    }

    private static void requireEntityLevel(ScriptContext ctx, Entity entity) {
        ServerLevel level = requireServerLevel(ctx);
        if (entity.level() != level) {
            throw new ScriptException("实体不属于当前 ServerLevel");
        }
        if (entity.isRemoved()) {
            throw new ScriptException("实体已经被移除");
        }
    }

    private static float requireNonNegativeFloat(Object value) {
        double number = requireNumber(value);
        if (number < 0 || number > Float.MAX_VALUE) {
            throw new ScriptException("数值必须在非负 float 范围内");
        }
        return (float) number;
    }

    private static String typeName(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof Double) {
            return "number";
        }
        if (value instanceof String) {
            return "string";
        }
        if (value instanceof Boolean) {
            return "boolean";
        }
        if (value instanceof List<?>) {
            return "list";
        }
        if (value instanceof Entity) {
            return "entity";
        }
        return "unsupported";
    }

    private static void requireValueType(Object value) {
        if (value == null || value instanceof Boolean || value instanceof Entity
                || value instanceof ServerLevel) {
            return;
        }
        if (value instanceof Double number) {
            if (!Double.isFinite(number)) {
                throw new ScriptException("值不能是 NaN 或 Infinity");
            }
            return;
        }
        if (value instanceof String string) {
            if (string.length() > MAX_STRING_LENGTH) {
                throw new ScriptException("字符串长度超限");
            }
            return;
        }
        if (value instanceof List<?> list) {
            if (list.size() > MAX_LIST_SIZE) {
                throw new ScriptException("列表长度超限");
            }
            return;
        }
        throw new ScriptException(
                "不支持的值类型；数字必须使用 Double: " + value.getClass().getName()
        );
    }

    private static void validateState(Map<String, Object> state) {
        if (state.size() > MAX_STATE_ENTRIES) {
            throw new ScriptException("state Map 条目数量超限");
        }
        ValueValidator validator = new ValueValidator();
        for (Map.Entry<?, ?> entry : state.entrySet()) {
            if (!(entry.getKey() instanceof String key)
                    || key.length() > MAX_STRING_LENGTH) {
                throw new ScriptException("state Map 的键必须是长度受限的 String");
            }
            validator.visit(entry.getValue(), 0);
        }
    }

    private static void validateValue(Object value) {
        new ValueValidator().visit(value, 0);
    }

    /**
     * 禁止循环列表，避免打印、校验和外部持久化遇到无限递归。
     * 对共享子列表允许引用别名；使用 identity Map，避免调用 List.equals。
     */
    private static final class ValueValidator {
        private final IdentityHashMap<List<?>, Boolean> active = new IdentityHashMap<>();
        private final IdentityHashMap<List<?>, Integer> heights = new IdentityHashMap<>();
        private int nodes;

        int visit(Object value, int depth) {
            if (++nodes > MAX_VALUE_NODES) {
                throw new ScriptException("值结构过大");
            }
            if (depth > MAX_VALUE_DEPTH) {
                throw new ScriptException("列表嵌套过深");
            }
            requireValueType(value);
            if (!(value instanceof List<?> list)) {
                return 0;
            }
            if (active.containsKey(list)) {
                throw new ScriptException("不允许循环引用的列表");
            }
            Integer knownHeight = heights.get(list);
            if (knownHeight != null) {
                if (depth + knownHeight > MAX_VALUE_DEPTH) {
                    throw new ScriptException("列表嵌套过深");
                }
                return knownHeight;
            }

            active.put(list, Boolean.TRUE);
            int height = 0;
            for (Object element : list) {
                height = Math.max(height, 1 + visit(element, depth + 1));
            }
            active.remove(list);
            heights.put(list, height);
            return height;
        }
    }

    private static void ensureCanInsert(List<Object> target, Object value) {
        validateValue(value);
        if (!(value instanceof List<?> list)) {
            return;
        }
        Deque<List<?>> pending = new ArrayDeque<>();
        IdentityHashMap<List<?>, Boolean> visited = new IdentityHashMap<>();
        pending.push(list);
        int inspected = 0;
        while (!pending.isEmpty()) {
            List<?> item = pending.pop();
            if (item == target) {
                throw new ScriptException("列表修改会产生循环引用");
            }
            if (visited.put(item, Boolean.TRUE) != null) {
                continue;
            }
            for (Object element : item) {
                if (++inspected > MAX_VALUE_NODES) {
                    throw new ScriptException("列表结构过大");
                }
                if (element instanceof List<?> child) {
                    pending.push(child);
                }
            }
        }
    }

    private static String stringify(Object value) {
        StringBuilder builder = new StringBuilder();
        IdentityHashMap<List<?>, Boolean> active = new IdentityHashMap<>();
        int[] visited = {0};
        appendValue(builder, value, active, visited, 0);
        return builder.toString();
    }

    private static void appendValue(
            StringBuilder out,
            Object value,
            IdentityHashMap<List<?>, Boolean> active,
            int[] visited,
            int depth
    ) {
        if (++visited[0] > MAX_VALUE_NODES || depth > MAX_VALUE_DEPTH) {
            throw new ScriptException("值结构过大或嵌套过深");
        }
        requireValueType(value);
        if (value == null) {
            appendLimited(out, "null");
        } else if (value instanceof String string) {
            appendLimited(out, string);
        } else if (value instanceof Double || value instanceof Boolean) {
            appendLimited(out, value.toString());
        } else if (value instanceof Entity entity) {
            appendLimited(out, entity.getUUID().toString());
        } else if (value instanceof List<?> list) {
            if (active.put(list, Boolean.TRUE) != null) {
                throw new ScriptException("不能转换循环引用的列表");
            }
            appendLimited(out, "[");
            boolean first = true;
            for (Object element : list) {
                if (!first) {
                    appendLimited(out, ", ");
                }
                first = false;
                appendValue(out, element, active, visited, depth + 1);
            }
            appendLimited(out, "]");
            active.remove(list);
        }
    }

    private static void appendLimited(StringBuilder out, String text) {
        if ((long) out.length() + text.length() > MAX_STRING_LENGTH) {
            throw new ScriptException("字符串转换结果过长");
        }
        out.append(text);
    }

    private static String errorText(Throwable error) {
        if (error instanceof StackOverflowError) {
            return "脚本或 API 的 Java 调用栈溢出";
        }
        if (error instanceof OutOfMemoryError) {
            return "脚本或 API 执行时内存不足";
        }
        String message = error.getMessage();
        if (message == null || message.isBlank()) {
            message = error.getClass().getSimpleName();
        } else if (!(error instanceof ScriptException)) {
            message = error.getClass().getSimpleName() + ": " + message;
        }
        if (message.length() > 4_096) {
            return message.substring(0, 4_096);
        }
        return message;
    }
}