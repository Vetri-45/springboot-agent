/*
 * My Own Coding Agent in Java using OLLAMA (100% free, local, no API key)
 *
 * What it can do:
 *   - list files, read files, write/create files inside a "workspace" folder
 *   - run shell commands (asks YOUR approval first)
 *   - loops (plan -> act -> check result) until the task is done
 *
 * Setup (Windows):
 *   1. Ollama must be running (open the Ollama app, or run: ollama serve)
 *   2. JDK 17+. (No gson jar needed any more - JSON support is built in.)
 *   3. Pick a model that supports tools (run "ollama list" to see yours), e.g.
 *        qwen2.5-coder, qwen3, llama3.1, llama3.2, mistral-nemo
 *      then run:
 *        set OLLAMA_MODEL=qwen2.5-coder:7b
 *        java OllamaAgent.java
 *
 * If OLLAMA_MODEL is not set, the first installed model is used.
 *
 * Optional environment variables:
 *   OLLAMA_URL       (default: http://localhost:11434)
 *   OLLAMA_CTX       (default: 8192, context size in tokens)
 *   AGENT_WORKSPACE  (default: workspace)
 */

import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.*;

public class OllamaAgent {

    static final String BASE_URL = envOr("OLLAMA_URL", "http://localhost:11434");
    static final int NUM_CTX = Integer.parseInt(envOr("OLLAMA_CTX", "8192"));
    static final Path WORKSPACE = Paths.get(envOr("AGENT_WORKSPACE", "workspace")).toAbsolutePath().normalize();
    static final int MAX_STEPS = 25;

    static final Gson GSON = new Gson();
    static final HttpClient HTTP = HttpClient.newHttpClient();
    static final Scanner IN = new Scanner(System.in);
    static String model;

    static final String SYSTEM_PROMPT =
        "You are an expert coding agent working inside the folder: " + WORKSPACE + "\n"
        + "You can list, read and write files, and run shell commands using your tools.\n\n"
        + "Rules:\n"
        + "- Always look at existing files (list_files / read_file) before changing them.\n"
        + "- Write complete, working code. Use write_file to create or overwrite files.\n"
        + "- After writing code, compile/run it or its tests with run_command to verify it works,\n"
        + "  then fix any errors you see.\n"
        + "- File paths are relative to the workspace. Never touch files outside it.\n"
        + "- Never run destructive commands.\n"
        + "- When finished, give a short summary of what you did and which files changed.\n";

    static String envOr(String key, String fallback) {
        String v = System.getenv(key);
        return (v == null || v.isBlank()) ? fallback : v;
    }

    // ------------------------------------------------------------------ TOOLS

    static Path safePath(String path) {
        Path full = WORKSPACE.resolve(path).normalize();
        if (!full.startsWith(WORKSPACE)) throw new IllegalArgumentException("Path is outside the workspace.");
        return full;
    }

    static String listFiles(String directory) {
        try {
            Path base = safePath(directory == null || directory.isBlank() ? "." : directory);
            try (Stream<Path> s = Files.walk(base)) {
                String out = s.filter(p -> !p.equals(base))
                        .map(p -> WORKSPACE.relativize(p).toString().replace('\\', '/') + (Files.isDirectory(p) ? "/" : ""))
                        .sorted().limit(300).collect(Collectors.joining("\n"));
                return out.isEmpty() ? "(empty)" : out;
            }
        } catch (Exception e) {
            return "ERROR: " + e.getMessage();
        }
    }

    static String readFile(String path) {
        try {
            String text = Files.readString(safePath(path), StandardCharsets.UTF_8);
            return text.length() > 20000 ? text.substring(0, 20000) + "\n...[truncated]" : text;
        } catch (Exception e) {
            return "ERROR: " + e.getMessage();
        }
    }

    static String writeFile(String path, String content) {
        try {
            Path full = safePath(path);
            if (full.getParent() != null) Files.createDirectories(full.getParent());
            Files.writeString(full, content, StandardCharsets.UTF_8);
            return "OK: wrote " + content.length() + " characters to " + path;
        } catch (Exception e) {
            return "ERROR: " + e.getMessage();
        }
    }

    static String runCommand(String command) {
        System.out.println("\n[agent wants to run] " + command);
        System.out.print("Allow? (y/n): ");
        if (!IN.nextLine().trim().equalsIgnoreCase("y")) return "DENIED by user.";
        try {
            boolean windows = System.getProperty("os.name").toLowerCase().contains("win");
            ProcessBuilder pb = windows
                    ? new ProcessBuilder("cmd", "/c", command)
                    : new ProcessBuilder("sh", "-c", command);
            pb.directory(WORKSPACE.toFile());
            pb.redirectErrorStream(true);
            Process proc = pb.start();
            String out;
            try (BufferedReader r = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = r.readLine()) != null && sb.length() < 8000) sb.append(line).append('\n');
                out = sb.toString().trim();
            }
            if (!proc.waitFor(120, TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                return "ERROR: command timed out after 120 seconds.";
            }
            return (out.isEmpty() ? "(no output)" : out) + "\n[exit code " + proc.exitValue() + "]";
        } catch (Exception e) {
            return "ERROR: " + e.getMessage();
        }
    }

    static String callTool(String name, JsonObject args) {
        switch (name) {
            case "list_files":  return listFiles(str(args, "directory"));
            case "read_file":   return readFile(str(args, "path"));
            case "write_file":  return writeFile(str(args, "path"), str(args, "content"));
            case "run_command": return runCommand(str(args, "command"));
            default:            return "ERROR: unknown tool " + name;
        }
    }

    static String str(JsonObject o, String key) {
        return o != null && o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : "";
    }

    // ------------------------------------------------- TOOL DECLARATIONS (JSON)

    static JsonObject tool(String name, String description, LinkedHashMap<String, String> params, List<String> required) {
        JsonObject props = new JsonObject();
        params.forEach((k, v) -> {
            JsonObject p = new JsonObject();
            p.addProperty("type", "string");
            p.addProperty("description", v);
            props.add(k, p);
        });
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.add("properties", props);
        JsonArray req = new JsonArray();
        required.forEach(req::add);
        schema.add("required", req);

        JsonObject fn = new JsonObject();
        fn.addProperty("name", name);
        fn.addProperty("description", description);
        fn.add("parameters", schema);
        JsonObject t = new JsonObject();
        t.addProperty("type", "function");
        t.add("function", fn);
        return t;
    }

    static LinkedHashMap<String, String> params(String... kv) {
        LinkedHashMap<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    static JsonArray toolDeclarations() {
        JsonArray tools = new JsonArray();
        tools.add(tool("list_files", "List files and folders in a directory of the workspace.",
                params("directory", "Folder path relative to the workspace. Use \".\" for the root."), List.of()));
        tools.add(tool("read_file", "Read a text file from the workspace and return its contents.",
                params("path", "File path relative to the workspace."), List.of("path")));
        tools.add(tool("write_file", "Create or overwrite a file in the workspace with the given content.",
                params("path", "File path relative to the workspace (folders are created automatically).",
                       "content", "The full text to write into the file."),
                List.of("path", "content")));
        tools.add(tool("run_command", "Run a shell command inside the workspace and return its output. The user must approve every command.",
                params("command", "The shell command to run, e.g. \"javac Main.java && java Main\"."),
                List.of("command")));
        return tools;
    }

    // ----------------------------------------------------------- OLLAMA CALLS

    static String pickModel() throws Exception {
        String wanted = System.getenv("OLLAMA_MODEL");
        if (wanted != null && !wanted.isBlank()) return wanted;
        HttpRequest req = HttpRequest.newBuilder().uri(URI.create(BASE_URL + "/api/tags")).GET().build();
        HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        JsonArray models = JsonParser.parseString(resp.body()).getAsJsonObject().getAsJsonArray("models");
        if (models == null || models.size() == 0) {
            throw new IllegalStateException("No models installed. Run: ollama pull qwen2.5-coder");
        }
        System.out.println("Installed models:");
        for (JsonElement m : models) System.out.println("  - " + m.getAsJsonObject().get("name").getAsString());
        return models.get(0).getAsJsonObject().get("name").getAsString();
    }

    static JsonObject callOllama(JsonArray messages) throws Exception {
        JsonObject body = new JsonObject();
        body.addProperty("model", model);
        body.add("messages", messages);
        body.add("tools", toolDeclarations());
        body.addProperty("stream", false);
        JsonObject options = new JsonObject();
        options.addProperty("num_ctx", NUM_CTX);
        body.add("options", options);

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + "/api/chat"))
                .timeout(Duration.ofMinutes(15))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body), StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) {
            throw new IOException("Ollama error " + resp.statusCode() + ": " + resp.body()
                    + "\n(If it says the model does not support tools, pick another model, e.g. qwen2.5-coder or llama3.1)");
        }
        return JsonParser.parseString(resp.body()).getAsJsonObject();
    }

    // ------------------------------------------------------------ AGENT LOOP

    static JsonObject message(String role, String content) {
        JsonObject m = new JsonObject();
        m.addProperty("role", role);
        m.addProperty("content", content);
        return m;
    }

    static void runTask(JsonArray messages, String task) throws Exception {
        messages.add(message("user", task));

        for (int step = 0; step < MAX_STEPS; step++) {
            System.out.println("[thinking...]");
            JsonObject response = callOllama(messages);
            JsonObject msg = response.getAsJsonObject("message");
            messages.add(msg);   // keep the assistant turn exactly as returned

            JsonArray calls = msg.has("tool_calls") && msg.get("tool_calls").isJsonArray()
                    ? msg.getAsJsonArray("tool_calls") : new JsonArray();

            if (calls.size() == 0) {
                String text = msg.has("content") ? msg.get("content").getAsString().trim() : "";
                System.out.println("\nAgent> " + text + "\n");
                return;
            }

            for (JsonElement el : calls) {
                JsonObject fn = el.getAsJsonObject().getAsJsonObject("function");
                String name = fn.get("name").getAsString();
                JsonObject args = new JsonObject();
                if (fn.has("arguments")) {
                    JsonElement a = fn.get("arguments");
                    args = a.isJsonObject() ? a.getAsJsonObject()
                            : JsonParser.parseString(a.getAsString()).getAsJsonObject();
                }
                System.out.println("[tool] " + name + " " + abbreviate(args.toString()));
                String result = callTool(name, args);

                JsonObject toolMsg = message("tool", result);
                toolMsg.addProperty("tool_name", name);
                messages.add(toolMsg);
            }
        }
        System.out.println("\nAgent> Stopped after " + MAX_STEPS + " steps. Tell me to continue if needed.\n");
    }

    static String abbreviate(String s) {
        return s.length() > 120 ? s.substring(0, 120) + "..." : s;
    }

    public static void main(String[] args) throws Exception {
        try {
            model = pickModel();
        } catch (java.net.ConnectException e) {
            System.out.println("Cannot reach Ollama at " + BASE_URL + ". Open the Ollama app (or run: ollama serve) and try again.");
            return;
        } catch (Exception e) {
            System.out.println("Problem talking to Ollama: " + e);
            return;
        }
        Files.createDirectories(WORKSPACE);
        System.out.println("Coding agent ready. Model: " + model);
        System.out.println("Workspace: " + WORKSPACE);
        System.out.println("Type your task (or 'exit').\n");

        JsonArray messages = new JsonArray();
        messages.add(message("system", SYSTEM_PROMPT));
        while (true) {
            System.out.print("You> ");
            if (!IN.hasNextLine()) break;
            String task = IN.nextLine().trim();
            if (task.equalsIgnoreCase("exit") || task.equalsIgnoreCase("quit")) break;
            if (task.isEmpty()) continue;
            try {
                runTask(messages, task);
            } catch (Exception e) {
                System.out.println("\n[error] " + e.getMessage() + "\n");
            }
        }
    }

    // ===================================================================
    // BUILT-IN JSON (replaces the Gson library - no gson jar needed)
    // A small copy of the Gson classes this program uses, with the same names,
    // so the rest of the code works unchanged. Run with:  java OllamaAgent.java
    // ===================================================================

    static abstract class JsonElement {
        boolean isJsonObject() { return this instanceof JsonObject; }
        boolean isJsonArray() { return this instanceof JsonArray; }
        boolean isJsonNull() { return this instanceof JsonNull; }
        boolean isJsonPrimitive() { return this instanceof JsonPrimitive; }
        JsonObject getAsJsonObject() {
            if (this instanceof JsonObject o) return o;
            throw new IllegalStateException("Not a JSON object: " + this);
        }
        JsonArray getAsJsonArray() {
            if (this instanceof JsonArray a) return a;
            throw new IllegalStateException("Not a JSON array: " + this);
        }
        String getAsString() { throw new UnsupportedOperationException("Not a JSON value: " + this); }
        int getAsInt() { return (int) Double.parseDouble(getAsString()); }
        long getAsLong() { return (long) Double.parseDouble(getAsString()); }
        double getAsDouble() { return Double.parseDouble(getAsString()); }
        boolean getAsBoolean() { return Boolean.parseBoolean(getAsString()); }
        abstract void write(StringBuilder sb, String indent, String step);
        @Override public String toString() { StringBuilder sb = new StringBuilder(); write(sb, "", null); return sb.toString(); }
    }

    static final class JsonNull extends JsonElement {
        static final JsonNull INSTANCE = new JsonNull();
        void write(StringBuilder sb, String indent, String step) { sb.append("null"); }
    }

    static final class JsonPrimitive extends JsonElement {
        final Object value;   // String, Boolean, or a number kept as its exact text
        final boolean number;
        JsonPrimitive(String s) { value = s; number = false; }
        JsonPrimitive(Boolean b) { value = b; number = false; }
        JsonPrimitive(Number n) { value = numberText(n); number = true; }
        private JsonPrimitive(String text, boolean isNumber) { value = text; number = isNumber; }
        static JsonPrimitive ofNumberText(String text) { return new JsonPrimitive(text, true); }
        static String numberText(Number n) {
            if (n instanceof Double d && (d.isNaN() || d.isInfinite())) throw new IllegalArgumentException("Bad number " + d);
            if (n instanceof Float f && (f.isNaN() || f.isInfinite())) throw new IllegalArgumentException("Bad number " + f);
            return n.toString();
        }
        boolean isString() { return !number && value instanceof String; }
        @Override String getAsString() { return String.valueOf(value); }
        @Override boolean getAsBoolean() { return value instanceof Boolean b ? b : Boolean.parseBoolean(getAsString()); }
        void write(StringBuilder sb, String indent, String step) {
            if (isString()) quote(sb, (String) value); else sb.append(value);
        }
        @Override public boolean equals(Object o) { return o instanceof JsonPrimitive p && p.value.equals(value); }
        @Override public int hashCode() { return value.hashCode(); }
    }

    static final class JsonObject extends JsonElement {
        private final LinkedHashMap<String, JsonElement> members = new LinkedHashMap<>();
        void add(String key, JsonElement value) { members.put(key, value == null ? JsonNull.INSTANCE : value); }
        void addProperty(String key, String value) { add(key, value == null ? JsonNull.INSTANCE : new JsonPrimitive(value)); }
        void addProperty(String key, Number value) { add(key, value == null ? JsonNull.INSTANCE : new JsonPrimitive(value)); }
        void addProperty(String key, Boolean value) { add(key, value == null ? JsonNull.INSTANCE : new JsonPrimitive(value)); }
        JsonElement remove(String key) { return members.remove(key); }
        boolean has(String key) { return members.containsKey(key); }
        JsonElement get(String key) { return members.get(key); }
        JsonObject getAsJsonObject(String key) { JsonElement e = members.get(key); return e == null ? null : e.getAsJsonObject(); }
        JsonArray getAsJsonArray(String key) { JsonElement e = members.get(key); return e == null ? null : e.getAsJsonArray(); }
        Set<Map.Entry<String, JsonElement>> entrySet() { return members.entrySet(); }
        Set<String> keySet() { return members.keySet(); }
        int size() { return members.size(); }
        void write(StringBuilder sb, String indent, String step) {
            if (members.isEmpty()) { sb.append("{}"); return; }
            String inner = step == null ? null : indent + step;
            sb.append('{');
            boolean first = true;
            for (Map.Entry<String, JsonElement> e : members.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                if (inner != null) sb.append('\n').append(inner);
                quote(sb, e.getKey());
                sb.append(step == null ? ":" : ": ");
                e.getValue().write(sb, inner, step);
            }
            if (step != null) sb.append('\n').append(indent);
            sb.append('}');
        }
    }

    static final class JsonArray extends JsonElement implements Iterable<JsonElement> {
        private final ArrayList<JsonElement> items = new ArrayList<>();
        void add(JsonElement e) { items.add(e == null ? JsonNull.INSTANCE : e); }
        void add(String s) { add(s == null ? JsonNull.INSTANCE : new JsonPrimitive(s)); }
        void add(Number n) { add(n == null ? JsonNull.INSTANCE : new JsonPrimitive(n)); }
        void add(Boolean b) { add(b == null ? JsonNull.INSTANCE : new JsonPrimitive(b)); }
        JsonElement get(int i) { return items.get(i); }
        JsonElement remove(int i) { return items.remove(i); }
        int size() { return items.size(); }
        boolean isEmpty() { return items.isEmpty(); }
        public Iterator<JsonElement> iterator() { return items.iterator(); }
        void write(StringBuilder sb, String indent, String step) {
            if (items.isEmpty()) { sb.append("[]"); return; }
            String inner = step == null ? null : indent + step;
            sb.append('[');
            for (int i = 0; i < items.size(); i++) {
                if (i > 0) sb.append(',');
                if (inner != null) sb.append('\n').append(inner);
                items.get(i).write(sb, inner, step);
            }
            if (step != null) sb.append('\n').append(indent);
            sb.append(']');
        }
    }

    static void quote(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                default:
                    if (c < 0x20 || c == ' ' || c == ' ') sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        sb.append('"');
    }

    static final class JsonParser {
        private final String s;
        private int i;
        private JsonParser(String s) { this.s = s; }

        static JsonElement parseString(String text) {
            if (text == null) throw new IllegalArgumentException("JSON text is null");
            JsonParser p = new JsonParser(text);
            p.ws();
            JsonElement e = p.value(0);
            p.ws();
            if (p.i != text.length()) throw p.error("Unexpected text after JSON");
            return e;
        }

        private RuntimeException error(String msg) {
            return new IllegalArgumentException(msg + " at position " + i);
        }
        private void ws() { while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++; }
        private char peek() { if (i >= s.length()) throw error("Unexpected end of JSON"); return s.charAt(i); }

        private JsonElement value(int depth) {
            if (depth > 500) throw error("JSON is nested too deeply");
            char c = peek();
            if (c == '{') return object(depth);
            if (c == '[') return array(depth);
            if (c == '"') return new JsonPrimitive(string());
            if (s.startsWith("true", i)) { i += 4; return new JsonPrimitive(Boolean.TRUE); }
            if (s.startsWith("false", i)) { i += 5; return new JsonPrimitive(Boolean.FALSE); }
            if (s.startsWith("null", i)) { i += 4; return JsonNull.INSTANCE; }
            if (c == '-' || (c >= '0' && c <= '9')) return number();
            throw error("Unexpected character '" + c + "'");
        }

        private JsonObject object(int depth) {
            JsonObject o = new JsonObject();
            i++; ws();
            if (peek() == '}') { i++; return o; }
            while (true) {
                ws();
                if (peek() != '"') throw error("Expected a property name");
                String key = string();
                ws();
                if (peek() != ':') throw error("Expected ':'");
                i++; ws();
                o.add(key, value(depth + 1));
                ws();
                char c = peek(); i++;
                if (c == '}') return o;
                if (c != ',') throw error("Expected ',' or '}'");
            }
        }

        private JsonArray array(int depth) {
            JsonArray a = new JsonArray();
            i++; ws();
            if (peek() == ']') { i++; return a; }
            while (true) {
                ws();
                a.add(value(depth + 1));
                ws();
                char c = peek(); i++;
                if (c == ']') return a;
                if (c != ',') throw error("Expected ',' or ']'");
            }
        }

        private String string() {
            i++;   // opening quote
            StringBuilder sb = new StringBuilder();
            while (true) {
                char c = peek(); i++;
                if (c == '"') return sb.toString();
                if (c != '\\') { sb.append(c); continue; }
                char e = peek(); i++;
                switch (e) {
                    case '"': sb.append('"'); break;
                    case '\\': sb.append('\\'); break;
                    case '/': sb.append('/'); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'u':
                        if (i + 4 > s.length()) throw error("Bad \\u escape");
                        try { sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16)); }
                        catch (NumberFormatException ex) { throw error("Bad \\u escape"); }
                        i += 4;
                        break;
                    default: throw error("Bad escape \\" + e);
                }
            }
        }

        private JsonPrimitive number() {
            int start = i;
            if (s.charAt(i) == '-') i++;
            while (i < s.length() && "0123456789.eE+-".indexOf(s.charAt(i)) >= 0) i++;
            String text = s.substring(start, i);
            try { Double.parseDouble(text); } catch (NumberFormatException ex) { throw error("Bad number '" + text + "'"); }
            return JsonPrimitive.ofNumberText(text);
        }
    }

    /** Turns JSON elements and plain Java values (Map, List, arrays, String, numbers) into JSON text. */
    static final class Gson {
        private final boolean pretty;
        Gson() { this(false); }
        Gson(boolean pretty) { this.pretty = pretty; }

        String toJson(Object value) {
            StringBuilder sb = new StringBuilder();
            toTree(value).write(sb, "", pretty ? "  " : null);
            return sb.toString();
        }

        static JsonElement toTree(Object v) {
            if (v == null) return JsonNull.INSTANCE;
            if (v instanceof JsonElement e) return e;
            if (v instanceof String s) return new JsonPrimitive(s);
            if (v instanceof Character c) return new JsonPrimitive(String.valueOf(c));
            if (v instanceof Boolean b) return new JsonPrimitive(b);
            if (v instanceof Number n) return new JsonPrimitive(n);
            if (v instanceof Map<?, ?> m) {
                JsonObject o = new JsonObject();
                m.forEach((k, val) -> o.add(String.valueOf(k), toTree(val)));
                return o;
            }
            if (v instanceof Iterable<?> it) {
                JsonArray a = new JsonArray();
                for (Object x : it) a.add(toTree(x));
                return a;
            }
            if (v.getClass().isArray()) {
                JsonArray a = new JsonArray();
                int n = java.lang.reflect.Array.getLength(v);
                for (int k = 0; k < n; k++) a.add(toTree(java.lang.reflect.Array.get(v, k)));
                return a;
            }
            return new JsonPrimitive(String.valueOf(v));
        }
    }

    static final class GsonBuilder {
        private boolean pretty;
        GsonBuilder setPrettyPrinting() { pretty = true; return this; }
        GsonBuilder disableHtmlEscaping() { return this; }
        Gson create() { return new Gson(pretty); }
    }
}
