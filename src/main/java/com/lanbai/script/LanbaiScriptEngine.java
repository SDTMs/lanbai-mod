package com.lanbai.script;

import com.lanbai.script.LanbaiScriptVm.ApiRegistry;
import com.lanbai.script.LanbaiScriptVm.CompilationResult;
import com.lanbai.script.LanbaiScriptVm.ExecutionResult;
import com.lanbai.script.LanbaiScriptVm.ScriptContext;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

public final class LanbaiScriptEngine {
    private static final System.Logger LOGGER =
            System.getLogger(LanbaiScriptEngine.class.getName());

    public static final LanbaiScriptEngine INSTANCE = new LanbaiScriptEngine();

    private final Map<String, LanbaiScriptVm> scripts = new LinkedHashMap<>();
    private final Map<String, Map<String, Object>> states = new HashMap<>();
    private final List<String> loadErrors = new ArrayList<>();
    private final ApiRegistry registry = LanbaiScriptVm.createDefaultApiRegistry();

    private Path directory;
    /** 重入保护：同一次事件执行期间不允许再次触发同名事件 */
    private final java.util.Set<String> running = new java.util.HashSet<>();

    private LanbaiScriptEngine() {
        LanbaiScriptApi.registerAll(registry);
    }

    public synchronized void loadAll(Path dir) {
        loadErrors.clear();

        final Path root;
        final List<Path> files;
        try {
            if (dir == null) {
                throw new IllegalArgumentException("Script directory must not be null");
            }
            root = dir.toAbsolutePath().normalize();
            if (!Files.isDirectory(root)) {
                throw new IOException("Script directory does not exist: " + root);
            }
            directory = root;

            try (Stream<Path> stream = Files.walk(root)) {
                files = stream
                        .filter(Files::isRegularFile)
                        .filter(path -> path.getFileName().toString().endsWith(".lbs"))
                        .sorted(Comparator.comparing(
                                path -> root.relativize(path).toString()))
                        .toList();
            }
        } catch (Exception exception) {
            recordLoadError("Cannot load script directory: "
                    + exceptionMessage(exception));
            return;
        }

        Map<String, LanbaiScriptVm> loaded = new LinkedHashMap<>();
        for (Path file : files) {
            String relative = root.relativize(file).toString()
                    .replace(file.getFileSystem().getSeparator(), "/");
            String id = relative.substring(0, relative.length() - ".lbs".length());
            try {
                String source = Files.readString(file, StandardCharsets.UTF_8);
                String error = compileInto(id, source, loaded);
                if (error != null) {
                    recordLoadError(error);
                }
            } catch (Exception exception) {
                recordLoadError("[" + id + "] Cannot read script: "
                        + exceptionMessage(exception));
            }
        }

        scripts.clear();
        scripts.putAll(loaded);
        states.keySet().retainAll(scripts.keySet());
        for (String id : scripts.keySet()) {
            states.computeIfAbsent(id, ignored -> new HashMap<>());
        }
    }

    public synchronized String load(String id, String source) {
        loadErrors.clear();
        String error = compileInto(id, source, scripts);
        if (error != null) {
            recordLoadError(error);
            return error;
        }
        states.computeIfAbsent(id, ignored -> new HashMap<>());
        return null;
    }

    public synchronized void reload() {
        if (directory == null) {
            loadErrors.clear();
            recordLoadError("Cannot reload: no script directory has been configured");
            return;
        }
        loadAll(directory);
    }

    public synchronized int fire(
            String eventName, ServerLevel level, Entity source, Entity target) {
        if (eventName == null || eventName.isBlank()) return 0;
        if (running.contains(eventName)) return 0;
        running.add(eventName);
        try {
            return fire0(eventName, level, source, target);
        } finally {
            running.remove(eventName);
        }
    }

    public synchronized int fire(
            String eventName, ServerLevel level, Entity source, Entity target,
            Map<String, Object> event) {
        if (eventName == null || eventName.isBlank()) return 0;
        if (running.contains(eventName)) return 0;
        running.add(eventName);
        try {
            return fire0(eventName, level, source, target, event);
        } finally {
            running.remove(eventName);
        }
    }

    private int fire0(
            String eventName, ServerLevel level, Entity source, Entity target) {
        return fire0(eventName, level, source, target, null);
    }

    private int fire0(
            String eventName, ServerLevel level, Entity source, Entity target,
            Map<String, Object> event) {
        if (eventName == null || eventName.isBlank()) {
            LOGGER.log(System.Logger.Level.ERROR,
                    "Cannot fire script event: event name must not be empty");
            return 0;
        }
        if (level == null) {
            LOGGER.log(System.Logger.Level.ERROR,
                    "Cannot fire script event '" + eventName
                            + "': server level must not be null");
            return 0;
        }

        int successful = 0;
        Map<String, LanbaiScriptVm> snapshot = new LinkedHashMap<>(scripts);

        for (Map.Entry<String, LanbaiScriptVm> entry : snapshot.entrySet()) {
            String id = entry.getKey();
            try {
                LanbaiScriptVm vm = entry.getValue();
                if (vm == null) {
                    throw new IllegalStateException("Script VM is null");
                }

                Map<String, Object> state =
                        states.computeIfAbsent(id, ignored -> new HashMap<>());
                ScriptContext context = new ScriptContext(level, source, target, state, event);
                ExecutionResult result = vm.invokeEvent(eventName, context);

                if (result == null) {
                    LOGGER.log(System.Logger.Level.ERROR,
                            "[" + id + "] Event '" + eventName
                                    + "' returned no execution result");
                } else if (result.success()) {
                    successful++;
                } else {
                    LOGGER.log(System.Logger.Level.ERROR,
                            "[" + id + "] Event '" + eventName + "' failed: "
                                    + errorMessage(result.error(), "Unknown execution error"));
                }
            } catch (Exception exception) {
                LOGGER.log(System.Logger.Level.ERROR,
                        "[" + id + "] Event '" + eventName + "' failed: "
                                + exceptionMessage(exception),
                        exception);
            }
        }

        return successful;
    }

    public synchronized List<String> errors() {
        return List.copyOf(loadErrors);
    }

    private String compileInto(
            String id, String source, Map<String, LanbaiScriptVm> destination) {
        String label = id == null ? "<null>" : id;
        try {
            if (id == null || id.isBlank()) {
                return "[" + label + "] Script ID must not be empty";
            }
            if (source == null) {
                return "[" + label + "] Script source must not be null";
            }

            CompilationResult result = LanbaiScriptVm.compile(source, registry);
            if (result == null) {
                return "[" + label + "] Compiler returned no compilation result";
            }
            if (!result.success()) {
                return "[" + label + "] "
                        + errorMessage(result.error(), "Unknown compilation error");
            }
            if (result.vm() == null) {
                return "[" + label + "] Compiler returned a null VM";
            }

            destination.put(id, result.vm());
            return null;
        } catch (Exception exception) {
            return "[" + label + "] Compilation failed: "
                    + exceptionMessage(exception);
        }
    }

    private void recordLoadError(String message) {
        loadErrors.add(message);
        LOGGER.log(System.Logger.Level.ERROR, message);
    }

    private static String exceptionMessage(Exception exception) {
        return errorMessage(
                exception.getMessage(), exception.getClass().getSimpleName());
    }

    private static String errorMessage(String message, String fallback) {
        return message == null || message.isBlank() ? fallback : message;
    }
}
