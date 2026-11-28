/*
 * SpringBoot Agent  -  by Vetrivel Balakrishnan
 * A free coding agent (plain Java) that builds full-stack Spring Boot + React projects.
 * AI: Ollama (local, free, no key) or Groq (cloud, free API key, much faster).
 *
 * Built-in abilities:
 *   - create_spring_boot_project : downloads a real project from start.spring.io (Maven, Java 17)
 *   - generate_crud              : writes Entity + Repository + Service + REST Controller from templates
 *   - generate_react_frontend    : animated React UI (Vite + Framer Motion) for your REST API
 *   - start_frontend             : runs the React dev server (needs Node.js)
 *   - list_files / read_file / write_file / edit_file
 *   - run_command                : build/test with Maven (asks YOUR approval first)
 *   - start_server / stop_server : runs the app in the background and reads its log
 *   - test_all_apis / http_request
 *
 * No extra libraries: JSON support is built in (the Gson jar is NOT needed any more). JDK 17+.
 *
 * Run (Windows, cmd):
 *   Ollama:  set OLLAMA_MODEL=qwen3:4b
 *            java SpringBootAgent.java
 *   Groq:    set GROQ_API_KEY=gsk_your_key_here        (free key: https://console.groq.com/keys)
 *            java SpringBootAgent.java
 *   Then open http://localhost:7070  (add --console for the command-line mode)
 *
 * Optional environment variables:
 *   AI_PROVIDER          ollama or groq (default: groq if GROQ_API_KEY is set, else ollama)
 *   GROQ_API_KEY         your Groq key (you can also paste it in the web page)
 *   GROQ_MODEL           default openai/gpt-oss-120b
 *   GROQ_URL             default https://api.groq.com/openai/v1
 *   GROQ_MAX_CHARS       max history size sent to Groq, default 40000 characters
 *   OLLAMA_MODEL         model name (default: qwen3:4b if installed, else first chat model)
 *   OLLAMA_URL           default http://localhost:11434
 *   OLLAMA_CTX           context tokens, default 16384
 *   OLLAMA_THINK         true/false, default false (false = faster; for Groq gpt-oss: medium vs low reasoning)
 *   AGENT_PORT           web page port, default 7070
 *   AGENT_WORKSPACE      default "workspace"
 *   AGENT_CMD_TIMEOUT    seconds per command, default 600
 *   AGENT_JAVA_VERSION   Java version for new projects, default 17
 *   AGENT_AUTO_APPROVE   true = do not ask before commands (default false)
 */

import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.util.regex.*;
import java.util.stream.*;
import java.util.zip.*;

public class SpringBootAgent {

    // ---------------------------------------------------------------- CONFIG
    static final String BASE_URL = envOr("OLLAMA_URL", "http://localhost:11434");
    static final int NUM_CTX = Integer.parseInt(envOr("OLLAMA_CTX", "16384"));
    static final boolean THINK = Boolean.parseBoolean(envOr("OLLAMA_THINK", "false"));
    static final int CMD_TIMEOUT = Integer.parseInt(envOr("AGENT_CMD_TIMEOUT", "600"));
    static final String JAVA_VERSION = envOr("AGENT_JAVA_VERSION", "17");
    static final boolean AUTO_APPROVE = Boolean.parseBoolean(envOr("AGENT_AUTO_APPROVE", "false"));
    static final Path WORKSPACE = Paths.get(envOr("AGENT_WORKSPACE", "workspace")).toAbsolutePath().normalize();
    static final int MAX_STEPS = 30;
    static final boolean WINDOWS = System.getProperty("os.name").toLowerCase().contains("win");
    static final String MVN = WINDOWS ? "mvnw.cmd" : "sh mvnw";
    static final Set<String> HIDDEN = Set.of("target", ".git", ".mvn", ".idea", "node_modules");

    // ---- AI provider: "ollama" (local, free, no key) or "groq" (cloud, free API key, much faster)
    static final String GROQ_URL = envOr("GROQ_URL", "https://api.groq.com/openai/v1");
    static final String GROQ_DEFAULT_MODEL = "openai/gpt-oss-120b";
    static final List<String> GROQ_FALLBACK_MODELS = List.of(
            "openai/gpt-oss-120b", "openai/gpt-oss-20b", "llama-3.3-70b-versatile", "llama-3.1-8b-instant");
    static final int GROQ_MAX_CHARS = Integer.parseInt(envOr("GROQ_MAX_CHARS", "40000"));
    static volatile String groqKey = envOr("GROQ_API_KEY", "").trim();
    static volatile String provider = normProvider(envOr("AI_PROVIDER", groqKey.isEmpty() ? "ollama" : "groq"));
    static volatile String ollamaModel = envOr("OLLAMA_MODEL", "");
    static volatile String groqModel = envOr("GROQ_MODEL", GROQ_DEFAULT_MODEL);
    static final AtomicInteger callIds = new AtomicInteger();

    static final Gson GSON = new Gson();
    static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
    static final Scanner IN = new Scanner(System.in);
    static volatile String model;
    static Process server;
    static Process frontend;

    static final String SYSTEM_PROMPT =
        "You are an expert Spring Boot coding agent. Workspace folder: " + WORKSPACE + "\n"
        + "Operating system: " + (WINDOWS ? "Windows (cmd)" : "Linux/Mac (sh)") + ". Java " + JAVA_VERSION + ", Maven wrapper command: " + MVN + "\n\n"
        + "To build a Spring Boot project, follow this exact workflow:\n"
        + "1. Call create_spring_boot_project(name, dependencies). Default dependencies: web,data-jpa,h2.\n"
        + "2. For every entity the user wants, call generate_crud(project, entity, fields). Fields look like \"name:String,price:Double,active:Boolean\".\n"
        + "   It writes the Entity, Repository, Service and REST Controller for you. Do NOT rewrite those files by hand.\n"
        + "3. Build: run_command(\"cd PROJECT && " + MVN + " -q -DskipTests package\"). If it fails, read the error, fix the file with edit_file, build again.\n"
        + "4. Call generate_react_frontend(PROJECT). It creates an animated React UI in PROJECT/frontend from the entities. Skip only if the user wants backend only.\n"
        + "5. Install and check the UI: run_command(\"cd PROJECT/frontend && npm install && npm run build\"). If npm is not found, tell the user to install Node.js LTS from nodejs.org and restart the terminal.\n"
        + "6. Run: start_server(PROJECT), then test_all_apis(PROJECT) to test every endpoint, then start_frontend(PROJECT) if a frontend exists.\n"
        + "7. Leave both servers running. Finish with a short summary: project folder, backend URL http://localhost:8080, UI URL http://localhost:5173, H2 console http://localhost:8080/h2-console.\n"
        + "   Only call stop_server if the user asks to stop.\n\n"
        + "Rules:\n"
        + "- Paths are relative to the workspace. Never touch files outside it.\n"
        + "- Use edit_file for small changes to existing files; use write_file only for new files.\n"
        + "- Look at files with read_file before editing them. Never run destructive commands.\n"
        + "- Never run 'spring-boot:run' with run_command (it never ends). Use start_server.\n"
        + "- To test APIs use test_all_apis(PROJECT) or http_request. Do not use curl with JSON (quotes break on Windows).\n"
        + "- Never repeat the same tool call more than twice. If something fails, read the error and change your approach.\n"
        + "- ALWAYS act by calling tools. Never write shell instructions for the user to run themselves.\n"
        + "- In the workflow above, PROJECT is only a placeholder. Never write the word PROJECT; use the real folder name.\n";

    static String envOr(String key, String fallback) {
        String v = System.getenv(key);
        return (v == null || v.isBlank()) ? fallback : v;
    }

    static String normProvider(String p) {
        return p != null && p.trim().equalsIgnoreCase("groq") ? "groq" : "ollama";
    }

    static boolean isGroq() { return "groq".equals(provider); }

    static String providerLabel() { return isGroq() ? "Groq" : "Ollama"; }

    // ----------------------------------------------------------- BASIC TOOLS

    /** Resolve a workspace-relative path and reject both lexical traversal and symlink escapes. */
    static Path safePath(String path) throws IOException {
        if (path == null) throw new IllegalArgumentException("Path is required.");
        Path full = WORKSPACE.resolve(path).normalize();
        if (!full.startsWith(WORKSPACE)) throw new IllegalArgumentException("Path is outside the workspace.");

        Path workspaceReal = WORKSPACE.toRealPath();
        Path existing = full;
        while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
            existing = existing.getParent();
        }
        if (existing == null || !existing.toRealPath().startsWith(workspaceReal)) {
            throw new IllegalArgumentException("Path resolves outside the workspace.");
        }
        return full;
    }

    static Path safeResolve(Path path) throws IOException {
        return safePath(WORKSPACE.relativize(path).toString());
    }

    static String listFiles(String directory) {
        try {
            Path base = safePath(directory == null || directory.isBlank() ? "." : directory);
            try (Stream<Path> s = Files.walk(base)) {
                String out = s.filter(p -> !p.equals(base))
                        .filter(p -> {
                            for (Path part : base.relativize(p)) if (HIDDEN.contains(part.toString())) return false;
                            return true;
                        })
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

    static String editFile(String path, String oldText, String newText) {
        try {
            Path full = safePath(path);
            String text = Files.readString(full, StandardCharsets.UTF_8);
            if (oldText.isEmpty()) return "ERROR: old_text is empty.";
            int first = text.indexOf(oldText);
            if (first < 0) return "ERROR: old_text not found in " + path + ". Use read_file and copy the exact text.";
            if (text.indexOf(oldText, first + 1) >= 0) return "ERROR: old_text appears more than once. Include more surrounding lines.";
            Files.writeString(full, text.substring(0, first) + newText + text.substring(first + oldText.length()), StandardCharsets.UTF_8);
            return "OK: edited " + path;
        } catch (Exception e) {
            return "ERROR: " + e.getMessage();
        }
    }

    static boolean approve(String what) {
        if (autoApprove) return true;
        if (webMode) return webApprove(what);
        System.out.println("\n[agent wants to] " + what);
        System.out.print("Allow? (y/n): ");
        return IN.nextLine().trim().equalsIgnoreCase("y");
    }

    static String tail(String s, int max) {
        return s.length() <= max ? s : "...[earlier output cut]\n" + s.substring(s.length() - max);
    }

    static String runCommand(String command) {
        if (!approve("run: " + command)) return "DENIED by user.";
        try {
            ProcessBuilder pb = WINDOWS ? new ProcessBuilder("cmd", "/c", command) : new ProcessBuilder("sh", "-c", command);
            pb.directory(WORKSPACE.toFile());
            pb.redirectErrorStream(true);
            Process proc = pb.start();
            proc.getOutputStream().close();
            StringBuffer out = new StringBuffer();
            Thread reader = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) out.append(line).append('\n');
                } catch (IOException ignored) { }
            });
            reader.setDaemon(true);
            reader.start();
            boolean done = proc.waitFor(CMD_TIMEOUT, TimeUnit.SECONDS);
            if (!done) {
                proc.descendants().forEach(ProcessHandle::destroyForcibly);
                proc.destroyForcibly();
            }
            reader.join(3000);
            String text = tail(out.toString().trim(), 6000);
            if (text.isEmpty()) text = "(no output)";
            return done ? text + "\n[exit code " + proc.exitValue() + "]"
                        : text + "\n[ERROR: killed after " + CMD_TIMEOUT + " seconds]";
        } catch (Exception e) {
            return "ERROR: " + e.getMessage();
        }
    }

    // ------------------------------------------------ SPRING BOOT PROJECT TOOL

    static String createSpringBootProject(String nameArg, String depsArg) {
        try {
            String name = nameArg.toLowerCase().replaceAll("[^a-z0-9-]", "");
            if (name.isEmpty()) name = "demo";
            String pkgPart = name.replaceAll("[^a-z0-9]", "");
            if (pkgPart.isEmpty() || Character.isDigit(pkgPart.charAt(0))) pkgPart = "app" + pkgPart;
            String deps = (depsArg == null || depsArg.isBlank() ? "web,data-jpa,h2" : depsArg)
                    .toLowerCase().replaceAll("[^a-z0-9,-]", "");

            Path target = safePath(name);
            if (Files.exists(target)) {
                if (!Files.isDirectory(target)) return "ERROR: target '" + name + "' exists and is not a directory.";
                try (Stream<Path> contents = Files.list(target)) {
                    if (contents.findAny().isPresent()) {
                        return "ERROR: folder '" + name + "' already exists and is not empty. Pick another name or continue working in it.";
                    }
                }
            }

            String url = "https://start.spring.io/starter.zip?type=maven-project&language=java&packaging=jar"
                    + "&groupId=com.example&artifactId=" + name + "&name=" + name
                    + "&packageName=com.example." + pkgPart + "&baseDir=" + name
                    + "&javaVersion=" + JAVA_VERSION + "&dependencies=" + deps;
            HttpResponse<byte[]> resp = HTTP.send(
                    HttpRequest.newBuilder().uri(URI.create(url)).timeout(Duration.ofSeconds(90)).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            byte[] data = resp.body();
            boolean isZip = data.length > 2 && data[0] == 'P' && data[1] == 'K';
            if (resp.statusCode() != 200 || !isZip) {
                return "ERROR: start.spring.io returned " + resp.statusCode() + ": "
                        + new String(data, StandardCharsets.UTF_8).substring(0, Math.min(400, data.length));
            }
            unzip(data, WORKSPACE);

            String props = "spring.application.name=" + name + "\nserver.port=8080\n";
            if (deps.contains("h2")) {
                props += "spring.datasource.url=jdbc:h2:mem:testdb\n"
                       + "spring.datasource.driverClassName=org.h2.Driver\n"
                       + "spring.datasource.username=sa\n"
                       + "spring.datasource.password=\n"
                       + "spring.jpa.hibernate.ddl-auto=update\n"
                       + "spring.jpa.show-sql=true\n"
                       + "spring.h2.console.enabled=true\n";
            }
            Files.writeString(safeResolve(target.resolve("src/main/resources/application.properties")), props);

            String readme = "# " + name + "\n\nGenerated by **SpringBoot Agent** - by Vetrivel Balakrishnan.\n\n"
                    + "## Run the backend (port 8080)\n\n    " + MVN + " spring-boot:run\n\n"
                    + "H2 console: http://localhost:8080/h2-console (JDBC URL `jdbc:h2:mem:testdb`, user `sa`, empty password)\n\n"
                    + "## Run the React frontend (needs Node.js)\n\n    cd frontend\n    npm install\n    npm run dev\n\n"
                    + "Open http://localhost:5173 (the dev server proxies /api to the backend).\n";
            Files.writeString(safeResolve(target.resolve("README.md")), readme, StandardCharsets.UTF_8);

            String[] base = findBasePackage(target);
            return "OK: created project '" + name + "' in workspace/" + name + " (dependencies: " + deps + ").\n"
                    + "Base package: " + (base == null ? "com.example." + pkgPart : base[0]) + "\n"
                    + "Next: call generate_crud(project=\"" + name + "\", entity=..., fields=...).";
        } catch (java.net.ConnectException e) {
            return "ERROR: cannot reach start.spring.io. Check the internet connection.";
        } catch (Exception e) {
            return "ERROR: " + e;
        }
    }

    static void unzip(byte[] data, Path root) throws IOException {
        Path rootReal = root.toRealPath();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(data))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                String entryName = e.getName().replace('\\', '/');
                if (entryName.startsWith("/") || entryName.matches("^[A-Za-z]:.*")
                        || Arrays.asList(entryName.split("/", -1)).contains("..")) {
                    throw new IOException("Unsafe zip entry: " + e.getName());
                }
                Path relative = Paths.get(entryName);
                if (relative.isAbsolute()) throw new IOException("Unsafe zip entry: " + e.getName());
                Path out = root.resolve(relative).normalize();
                if (!out.startsWith(root)) throw new IOException("Unsafe zip entry: " + e.getName());

                // Reject every existing symlink component, even one that points elsewhere inside the workspace.
                Path cursor = root;
                for (Path part : root.relativize(out)) {
                    cursor = cursor.resolve(part);
                    if (Files.isSymbolicLink(cursor)) throw new IOException("ZIP entry traverses a symbolic link: " + e.getName());
                    if (Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)
                            && !cursor.toRealPath().startsWith(rootReal)) {
                        throw new IOException("ZIP entry resolves outside extraction root: " + e.getName());
                    }
                }
                if (e.isDirectory()) {
                    Files.createDirectories(out);
                } else {
                    Files.createDirectories(out.getParent());
                    Files.copy(zis, out, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    /** Returns {basePackage, directoryOfApplicationClass} or null. */
    static String[] findBasePackage(Path projectDir) throws IOException {
        Path src = safeResolve(projectDir.resolve("src/main/java"));
        if (!Files.isDirectory(src)) return null;
        try (Stream<Path> s = Files.walk(src)) {
            for (Path p : (Iterable<Path>) s.filter(f -> f.toString().endsWith(".java")
                    && !Files.isSymbolicLink(f) && Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS))::iterator) {
                String text = Files.readString(p, StandardCharsets.UTF_8);
                if (text.contains("@SpringBootApplication")) {
                    Matcher m = Pattern.compile("(?m)^\\s*package\\s+([\\w.]+)\\s*;").matcher(text);
                    if (m.find()) return new String[]{m.group(1), p.getParent().toString()};
                }
            }
        }
        return null;
    }

    // ------------------------------------------------------- CRUD GENERATOR

    static final Map<String, String> TYPES = Map.ofEntries(
            Map.entry("string", "String"), Map.entry("integer", "Integer"), Map.entry("int", "Integer"),
            Map.entry("long", "Long"), Map.entry("double", "Double"), Map.entry("float", "Double"),
            Map.entry("boolean", "Boolean"), Map.entry("bool", "Boolean"),
            Map.entry("localdate", "LocalDate"), Map.entry("date", "LocalDate"));

    static String cap(String s) { return Character.toUpperCase(s.charAt(0)) + s.substring(1); }
    static String uncap(String s) { return Character.toLowerCase(s.charAt(0)) + s.substring(1); }

    static boolean validJavaIdentifier(String value) {
        if (value == null || value.isEmpty() || !javax.lang.model.SourceVersion.isIdentifier(value)
                || javax.lang.model.SourceVersion.isKeyword(value)) return false;
        return !Set.of("var", "record", "sealed", "permits", "yield", "_").contains(value);
    }

    static String plural(String word) {
        String w = word.toLowerCase();
        if (w.matches(".*[^aeiou]y")) return w.substring(0, w.length() - 1) + "ies";
        if (w.matches(".*(s|x|ch|sh)")) return w + "es";
        return w + "s";
    }

    static String generateCrud(String project, String entityArg, String fieldsArg) {
        try {
            Path proj = safePath(project);
            String[] base = findBasePackage(proj);
            if (base == null) return "ERROR: no Spring Boot project found in '" + project + "'. Call create_spring_boot_project first.";
            String pkg = base[0];
            Path srcDir = Paths.get(base[1]);

            String cleaned = entityArg == null ? "" : entityArg.trim();
            if (!cleaned.matches("[A-Za-z][A-Za-z0-9]*")) return "ERROR: invalid entity name '" + entityArg + "'. Use letters and digits, starting with a letter.";
            String entity = cap(cleaned);
            if (!validJavaIdentifier(entity)) return "ERROR: '" + entity + "' is not a valid Java class name.";
            String plural = plural(entity);

            List<String[]> fields = new ArrayList<>();   // {type, name}
            Set<String> fieldNames = new HashSet<>();
            String spec = (fieldsArg == null || fieldsArg.isBlank()) ? "name:String" : fieldsArg;
            for (String piece : spec.split(",")) {
                String item = piece.trim();
                if (item.isEmpty()) return "ERROR: empty field in field list.";
                String[] kv = item.split(":", 2);
                String fname = kv[0].trim();
                if (fname.equalsIgnoreCase("id")) continue;
                if (!fname.matches("[A-Za-z][A-Za-z0-9]*") || !validJavaIdentifier(fname)) {
                    return "ERROR: invalid Java field name '" + fname + "'. Use a valid identifier such as firstName.";
                }
                String fieldName = uncap(fname);
                if (!fieldNames.add(fieldName)) return "ERROR: duplicate field name '" + fieldName + "'.";
                String type = kv.length > 1 ? TYPES.get(kv[1].trim().toLowerCase(Locale.ROOT)) : "String";
                if (type == null) return "ERROR: unsupported type '" + kv[1].trim() + "'. Use String, Integer, Long, Double, Boolean or LocalDate.";
                fields.add(new String[]{type, fieldName});
            }
            if (fields.isEmpty()) return "ERROR: no valid fields given.";

            Path entityFile = safeResolve(srcDir.resolve("model/" + entity + ".java"));
            if (Files.exists(entityFile)) return "ERROR: " + entity + " already exists. Use edit_file to change it.";

            StringBuilder decls = new StringBuilder(), accessors = new StringBuilder(), copies = new StringBuilder();
            boolean usesDate = false;
            for (String[] f : fields) {
                if (f[0].equals("LocalDate")) usesDate = true;
                decls.append("    private ").append(f[0]).append(' ').append(f[1]).append(";\n");
                accessors.append("\n    public ").append(f[0]).append(" get").append(cap(f[1])).append("() { return ").append(f[1]).append("; }\n")
                         .append("    public void set").append(cap(f[1])).append('(').append(f[0]).append(' ').append(f[1])
                         .append(") { this.").append(f[1]).append(" = ").append(f[1]).append("; }\n");
                copies.append("            existing.set").append(cap(f[1])).append("(updated.get").append(cap(f[1])).append("());\n");
            }

            String entityCode = """
                    package @@PKG@@.model;

                    import jakarta.persistence.*;
                    @@DATEIMPORT@@
                    @Entity
                    @Table(name = "@@PLURAL@@")
                    public class @@E@@ {

                        @Id
                        @GeneratedValue(strategy = GenerationType.IDENTITY)
                        private Long id;

                    @@DECLS@@
                        public @@E@@() { }

                        public Long getId() { return id; }
                        public void setId(Long id) { this.id = id; }
                    @@ACCESSORS@@}
                    """;
            String repoCode = """
                    package @@PKG@@.repository;

                    import @@PKG@@.model.@@E@@;
                    import org.springframework.data.jpa.repository.JpaRepository;

                    public interface @@E@@Repository extends JpaRepository<@@E@@, Long> { }
                    """;
            String serviceCode = """
                    package @@PKG@@.service;

                    import @@PKG@@.model.@@E@@;
                    import @@PKG@@.repository.@@E@@Repository;
                    import org.springframework.stereotype.Service;

                    import java.util.List;
                    import java.util.Optional;

                    @Service
                    public class @@E@@Service {

                        private final @@E@@Repository repository;

                        public @@E@@Service(@@E@@Repository repository) {
                            this.repository = repository;
                        }

                        public List<@@E@@> findAll() { return repository.findAll(); }

                        public Optional<@@E@@> findById(Long id) { return repository.findById(id); }

                        public @@E@@ create(@@E@@ item) {
                            item.setId(null);
                            return repository.save(item);
                        }

                        public Optional<@@E@@> update(Long id, @@E@@ updated) {
                            return repository.findById(id).map(existing -> {
                    @@COPIES@@            return repository.save(existing);
                            });
                        }

                        public boolean delete(Long id) {
                            if (!repository.existsById(id)) return false;
                            repository.deleteById(id);
                            return true;
                        }
                    }
                    """;
            String controllerCode = """
                    package @@PKG@@.controller;

                    import @@PKG@@.model.@@E@@;
                    import @@PKG@@.service.@@E@@Service;
                    import org.springframework.http.HttpStatus;
                    import org.springframework.http.ResponseEntity;
                    import org.springframework.web.bind.annotation.*;

                    import java.util.List;

                    @RestController
                    @RequestMapping("/api/@@PLURAL@@")
                    public class @@E@@Controller {

                        private final @@E@@Service service;

                        public @@E@@Controller(@@E@@Service service) {
                            this.service = service;
                        }

                        @GetMapping
                        public List<@@E@@> getAll() {
                            return service.findAll();
                        }

                        @GetMapping("/{id}")
                        public ResponseEntity<@@E@@> getById(@PathVariable("id") Long id) {
                            return service.findById(id).map(ResponseEntity::ok).orElse(ResponseEntity.notFound().build());
                        }

                        @PostMapping
                        public ResponseEntity<@@E@@> create(@RequestBody @@E@@ item) {
                            return ResponseEntity.status(HttpStatus.CREATED).body(service.create(item));
                        }

                        @PutMapping("/{id}")
                        public ResponseEntity<@@E@@> update(@PathVariable("id") Long id, @RequestBody @@E@@ item) {
                            return service.update(id, item).map(ResponseEntity::ok).orElse(ResponseEntity.notFound().build());
                        }

                        @DeleteMapping("/{id}")
                        public ResponseEntity<Void> delete(@PathVariable("id") Long id) {
                            return service.delete(id) ? ResponseEntity.noContent().build() : ResponseEntity.notFound().build();
                        }
                    }
                    """;

            String[][] outputs = {
                    {"model/" + entity + ".java", entityCode},
                    {"repository/" + entity + "Repository.java", repoCode},
                    {"service/" + entity + "Service.java", serviceCode},
                    {"controller/" + entity + "Controller.java", controllerCode}};
            List<String> written = new ArrayList<>();
            for (String[] o : outputs) {
                String code = "// Generated by SpringBoot Agent by Vetrivel Balakrishnan\n" + o[1].replace("@@PKG@@", pkg).replace("@@E@@", entity).replace("@@PLURAL@@", plural)
                        .replace("@@DATEIMPORT@@", usesDate ? "import java.time.LocalDate;\n" : "")
                        .replace("@@DECLS@@", decls.toString()).replace("@@ACCESSORS@@", accessors.toString())
                        .replace("@@COPIES@@", copies.toString());
                Path out = safeResolve(srcDir.resolve(o[0]));
                Files.createDirectories(out.getParent());
                Files.writeString(out, code, StandardCharsets.UTF_8);
                written.add(WORKSPACE.relativize(out).toString().replace('\\', '/'));
            }
            return "OK: generated CRUD for " + entity + " (" + fields.size() + " fields). Files:\n  " + String.join("\n  ", written)
                    + "\nEndpoints: GET/POST /api/" + plural + ", GET/PUT/DELETE /api/" + plural + "/{id}";
        } catch (Exception e) {
            return "ERROR: " + e;
        }
    }

    // ---------------------------------------------------- BACKGROUND SERVER

    static String startServer(String project) {
        if (server != null && server.isAlive()) return "A server is already running. Call stop_server first.";
        if (!approve("start the Spring Boot server for '" + project + "' (" + MVN + " spring-boot:run)")) return "DENIED by user.";
        try {
            Path proj = safePath(project);
            Path log = safeResolve(proj.resolve("server.log"));
            ProcessBuilder pb = WINDOWS ? new ProcessBuilder("cmd", "/c", MVN + " spring-boot:run")
                                        : new ProcessBuilder("sh", "-c", MVN + " spring-boot:run");
            pb.directory(proj.toFile());
            pb.redirectErrorStream(true);
            pb.redirectOutput(log.toFile());
            server = pb.start();
            server.getOutputStream().close();

            long deadline = System.currentTimeMillis() + 180_000;
            String text = "";
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(2000);
                text = Files.exists(log) ? Files.readString(log, StandardCharsets.UTF_8) : "";
                if (text.contains("Started ") && text.contains(" seconds")) {
                    return "OK: server is running at http://localhost:8080 (H2 console: /h2-console)\n" + tail(text, 1500);
                }
                if (!server.isAlive() || text.contains("APPLICATION FAILED TO START")) {
                    return "ERROR: server failed to start. " + hint(text) + "Log:\n" + tail(text, 3000);
                }
            }
            return "Server is still starting after 3 minutes. Log so far:\n" + tail(text, 2000);
        } catch (Exception e) {
            return "ERROR: " + e;
        }
    }

    static String startFrontend(String project) {
        if (frontend != null && frontend.isAlive()) return "The React app is already running (http://localhost:5173).";
        try {
            Path fe = safePath(project + "/frontend");
            if (!Files.exists(fe.resolve("package.json"))) return "ERROR: no frontend yet. Call generate_react_frontend first.";
            if (!Files.isDirectory(fe.resolve("node_modules"))) {
                return "ERROR: dependencies are not installed. Run: cd " + project + "/frontend && npm install";
            }
            if (!approve("start the React dev server for '" + project + "' (npm run dev)")) return "DENIED by user.";
            Path log = safeResolve(fe.resolve("frontend.log"));
            ProcessBuilder pb = WINDOWS ? new ProcessBuilder("cmd", "/c", "npm run dev")
                                        : new ProcessBuilder("sh", "-c", "npm run dev");
            pb.directory(fe.toFile());
            pb.redirectErrorStream(true);
            pb.redirectOutput(log.toFile());
            pb.environment().put("NO_COLOR", "1");
            frontend = pb.start();
            frontend.getOutputStream().close();

            long deadline = System.currentTimeMillis() + 90_000;
            String text = "";
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(1500);
                text = Files.exists(log) ? Files.readString(log, StandardCharsets.UTF_8) : "";
                if (text.contains("Local:") || text.contains("localhost:")) {
                    return "OK: React app is running at http://localhost:5173 (see the log for the exact URL)\n" + tail(text, 800);
                }
                if (!frontend.isAlive()) return "ERROR: the React dev server stopped. Log:\n" + tail(text, 2000);
            }
            return "The React dev server is still starting. Log so far:\n" + tail(text, 1500);
        } catch (Exception e) {
            return "ERROR: " + e;
        }
    }

    static String stopServer() {
        boolean any = false;
        for (Process p : new Process[]{server, frontend}) {
            if (p != null && p.isAlive()) {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
                any = true;
            }
        }
        return any ? "OK: stopped the running servers." : "No server is running.";
    }

    // ------------------------------------------------------- REACT FRONTEND

    static final Gson PRETTY = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    static List<String> words(String camel) {
        return new ArrayList<>(Arrays.asList(camel.replaceAll("([a-z0-9])([A-Z])", "$1 $2").split(" ")));
    }

    static String label(String camel) {
        return words(camel).stream().map(w -> cap(w.toLowerCase())).collect(Collectors.joining(" "));
    }

    static String inputType(String type, String name) {
        String n = name.toLowerCase();
        switch (type) {
            case "Boolean":   return "checkbox";
            case "Integer":
            case "Long":
            case "Double":    return "number";
            case "LocalDate": return "date";
            default:
                if (n.contains("email")) return "email";
                if (n.contains("phone") || n.contains("mobile")) return "tel";
                if (n.contains("password")) return "password";
                if (n.contains("url") || n.contains("website")) return "url";
                return "text";
        }
    }

    static String generateReactFrontend(String project) {
        try {
            Path proj = safePath(project);
            String[] base = findBasePackage(proj);
            if (base == null) return "ERROR: no Spring Boot project found in '" + project + "'. Call create_spring_boot_project first.";
            Path srcDir = Paths.get(base[1]);
            Path modelDir = safeResolve(srcDir.resolve("model"));
            if (!Files.isDirectory(modelDir)) return "ERROR: the project has no entities yet. Call generate_crud first.";

            Pattern fieldPattern = Pattern.compile("(?m)^\\s*private\\s+(String|Integer|Long|Double|Boolean|LocalDate)\\s+(\\w+)\\s*;");
            Pattern mapping = Pattern.compile("@RequestMapping\\(\"/api/([^\"]+)\"\\)");
            List<Path> models;
            try (Stream<Path> s = Files.list(modelDir)) {
                models = s.filter(p -> p.toString().endsWith(".java") && !Files.isSymbolicLink(p)
                    && Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)).sorted().collect(Collectors.toList());
            }

            List<Map<String, Object>> entities = new ArrayList<>();
            for (Path m : models) {
                String entity = m.getFileName().toString().replace(".java", "");
                List<Map<String, String>> fields = new ArrayList<>();
                Matcher fm = fieldPattern.matcher(Files.readString(m, StandardCharsets.UTF_8));
                while (fm.find()) {
                    String type = fm.group(1), fname = fm.group(2);
                    if (fname.equals("id")) continue;
                    Map<String, String> f = new LinkedHashMap<>();
                    f.put("name", fname);
                    f.put("label", label(fname));
                    f.put("type", type);
                    f.put("input", inputType(type, fname));
                    fields.add(f);
                }
                if (fields.isEmpty()) continue;

                String plural = plural(entity);
                Path ctl = safeResolve(srcDir.resolve("controller/" + entity + "Controller.java"));
                if (Files.exists(ctl)) {
                    Matcher mm = mapping.matcher(Files.readString(ctl, StandardCharsets.UTF_8));
                    if (mm.find()) plural = mm.group(1);
                }
                List<String> w = words(entity);
                String last = w.remove(w.size() - 1);
                String title = (w.isEmpty() ? "" : String.join(" ", w) + " ") + cap(plural(last));

                Map<String, Object> e = new LinkedHashMap<>();
                e.put("name", entity);
                e.put("plural", plural);
                e.put("title", title);
                e.put("fields", fields);
                entities.add(e);
            }
            if (entities.isEmpty()) return "ERROR: no entities with fields were found. Call generate_crud first.";

            Path fe = safeResolve(proj.resolve("frontend"));
            String entitiesJs = "// Generated by SpringBoot Agent by Vetrivel Balakrishnan\n"
                    + "export const PROJECT_TITLE = " + PRETTY.toJson(project) + ";\n"
                    + "export const ENTITIES = " + PRETTY.toJson(entities) + ";\n";
            if (Files.exists(fe.resolve("package.json"))) {
                Files.writeString(safeResolve(fe.resolve("src/entities.js")), entitiesJs, StandardCharsets.UTF_8);
                return "OK: the frontend already exists. Updated src/entities.js with " + entities.size() + " entities (other files untouched).";
            }

            String name = proj.getFileName().toString();
            String[][] files = {
                    {"package.json", PACKAGE_JSON}, {"vite.config.js", VITE_CONFIG}, {"index.html", INDEX_HTML},
                    {".gitignore", "node_modules\ndist\n*.log\n"}, {"README.md", FE_README},
                    {"src/main.jsx", MAIN_JSX}, {"src/App.jsx", APP_JSX}, {"src/api.js", API_JS}, {"src/styles.css", STYLES_CSS},
                    {"src/components/Icons.jsx", ICONS_JSX}, {"src/components/Toasts.jsx", TOASTS_JSX},
                    {"src/components/FormModal.jsx", FORM_MODAL_JSX}, {"src/components/EntityPanel.jsx", ENTITY_PANEL_JSX}};
            List<String> written = new ArrayList<>();
            for (String[] f : files) {
                String content = f[1].replace("@@NAME@@", name);
                if (f[0].endsWith(".js") || f[0].endsWith(".jsx")) {
                    content = "// Generated by SpringBoot Agent by Vetrivel Balakrishnan\n" + content;
                } else if (f[0].endsWith(".css")) {
                    content = "/* Generated by SpringBoot Agent by Vetrivel Balakrishnan */\n" + content;
                }
                Path out = safeResolve(fe.resolve(f[0]));
                Files.createDirectories(out.getParent());
                Files.writeString(out, content, StandardCharsets.UTF_8);
                written.add(project + "/frontend/" + f[0]);
            }
            Files.writeString(safeResolve(fe.resolve("src/entities.js")), entitiesJs, StandardCharsets.UTF_8);
            written.add(project + "/frontend/src/entities.js");

            StringBuilder names = new StringBuilder();
            for (Map<String, Object> e : entities) names.append(names.length() > 0 ? ", " : "").append(e.get("name"));
            return "OK: created the animated React frontend (Vite + Framer Motion) for: " + names + ".\n"
                    + written.size() + " files written under " + project + "/frontend.\n"
                    + "Next: run_command(\"cd " + project + "/frontend && npm install && npm run build\"), then start_frontend(\"" + project + "\").";
        } catch (Exception e) {
            return "ERROR: " + e;
        }
    }

    static final String PACKAGE_JSON = """
        {
          "name": "@@NAME@@-frontend",
          "private": true,
          "version": "1.0.0",
          "type": "module",
          "scripts": {
            "dev": "vite",
            "build": "vite build",
            "preview": "vite preview"
          },
          "dependencies": {
            "framer-motion": "^11.11.17",
            "react": "^18.3.1",
            "react-dom": "^18.3.1"
          },
          "devDependencies": {
            "@vitejs/plugin-react": "^4.3.4",
            "vite": "^5.4.11"
          }
        }
        """;

    static final String VITE_CONFIG = """
        import { defineConfig } from 'vite'
        import react from '@vitejs/plugin-react'

        // The dev server proxies /api to the Spring Boot backend, so no CORS setup is needed.
        export default defineConfig({
          plugins: [react()],
          server: {
            port: 5173,
            proxy: {
              '/api': { target: 'http://localhost:8080', changeOrigin: true },
            },
          },
        })
        """;

    static final String INDEX_HTML = """
        <!doctype html>
        <html lang="en">
          <head>
            <meta charset="UTF-8" />
            <meta name="viewport" content="width=device-width, initial-scale=1.0" />
            <meta name="author" content="Vetrivel Balakrishnan" />
            <meta name="generator" content="SpringBoot Agent by Vetrivel Balakrishnan" />
            <title>@@NAME@@ | SpringBoot Agent</title>
            <link rel="preconnect" href="https://fonts.googleapis.com" />
            <link href="https://fonts.googleapis.com/css2?family=Inter:wght@400;500;600;700;800&display=swap" rel="stylesheet" />
          </head>
          <body>
            <div id="root"></div>
            <script type="module" src="/src/main.jsx"></script>
          </body>
        </html>
        """;

    static final String FE_README = """
        # @@NAME@@ - React frontend

        Generated by **SpringBoot Agent** - by Vetrivel Balakrishnan.

        An animated React UI (Vite + Framer Motion) for the Spring Boot REST API.

        ## Run

        1. Start the backend (port 8080) from the project root: `mvnw.cmd spring-boot:run`
        2. In this folder: `npm install` then `npm run dev`
        3. Open http://localhost:5173

        The dev server proxies `/api` to http://localhost:8080, so no CORS setup is needed.
        `src/entities.js` is generated from the model classes. After adding entities, ask the agent to run
        `generate_react_frontend` again; it only refreshes `src/entities.js` and keeps your other edits.
        """;

    static final String MAIN_JSX = """
        import React from 'react'
        import { createRoot } from 'react-dom/client'
        import App from './App.jsx'
        import './styles.css'

        createRoot(document.getElementById('root')).render(
          <React.StrictMode>
            <App />
          </React.StrictMode>
        )
        """;

    static final String API_JS = """
        async function request(path, options) {
          const res = await fetch(path, {
            headers: { 'Content-Type': 'application/json' },
            ...options,
          })
          if (!res.ok) {
            const text = await res.text().catch(() => '')
            throw new Error(text || 'Request failed (' + res.status + ')')
          }
          return res.status === 204 ? null : res.json()
        }

        export const api = {
          list: (plural) => request('/api/' + plural),
          create: (plural, body) => request('/api/' + plural, { method: 'POST', body: JSON.stringify(body) }),
          update: (plural, id, body) => request('/api/' + plural + '/' + id, { method: 'PUT', body: JSON.stringify(body) }),
          remove: (plural, id) => request('/api/' + plural + '/' + id, { method: 'DELETE' }),
        }
        """;

    static final String ICONS_JSX = """
        const base = {
          width: 18,
          height: 18,
          viewBox: '0 0 24 24',
          fill: 'none',
          stroke: 'currentColor',
          strokeWidth: 2,
          strokeLinecap: 'round',
          strokeLinejoin: 'round',
        }

        export const Plus = () => (
          <svg {...base}><path d="M12 5v14M5 12h14" /></svg>
        )
        export const X = () => (
          <svg {...base}><path d="M18 6L6 18M6 6l12 12" /></svg>
        )
        export const Search = () => (
          <svg {...base}><circle cx="11" cy="11" r="7" /><path d="M21 21l-4.3-4.3" /></svg>
        )
        export const Pencil = () => (
          <svg {...base}><path d="M12 20h9" /><path d="M16.5 3.5a2.1 2.1 0 013 3L7 19l-4 1 1-4z" /></svg>
        )
        export const Trash = () => (
          <svg {...base}><path d="M3 6h18" /><path d="M8 6V4h8v2" /><path d="M19 6l-1 14H6L5 6" /><path d="M10 11v6M14 11v6" /></svg>
        )
        export const Sun = () => (
          <svg {...base}><circle cx="12" cy="12" r="4" /><path d="M12 2v2M12 20v2M4.9 4.9l1.4 1.4M17.7 17.7l1.4 1.4M2 12h2M20 12h2M4.9 19.1l1.4-1.4M17.7 6.3l1.4-1.4" /></svg>
        )
        export const Moon = () => (
          <svg {...base}><path d="M21 12.8A9 9 0 1111.2 3a7 7 0 009.8 9.8z" /></svg>
        )
        export const Leaf = () => (
          <svg {...base}><path d="M11 20A7 7 0 019.8 6.1C15.5 5 17 4.5 19 2c1 2 2 4.5 2 8 0 5.5-4.8 10-10 10z" /><path d="M2 21c0-3 1.9-5.4 5-6" /></svg>
        )
        export const Inbox = () => (
          <svg {...base} width="44" height="44"><path d="M22 12h-6l-2 3h-4l-2-3H2" /><path d="M5.5 5.1L2 12v6a2 2 0 002 2h16a2 2 0 002-2v-6l-3.5-6.9A2 2 0 0016.8 4H7.2a2 2 0 00-1.7 1.1z" /></svg>
        )
        """;

    static final String TOASTS_JSX = """
        import { motion, AnimatePresence } from 'framer-motion'

        export default function Toasts({ toasts }) {
          return (
            <div className="toasts">
              <AnimatePresence>
                {toasts.map((t) => (
                  <motion.div
                    key={t.id}
                    layout
                    className={'toast ' + t.kind}
                    initial={{ opacity: 0, x: 60, scale: 0.9 }}
                    animate={{ opacity: 1, x: 0, scale: 1 }}
                    exit={{ opacity: 0, x: 60, scale: 0.9 }}
                    transition={{ type: 'spring', stiffness: 380, damping: 26 }}
                  >
                    {t.message}
                  </motion.div>
                ))}
              </AnimatePresence>
            </div>
          )
        }
        """;

    static final String FORM_MODAL_JSX = """
        import { useState } from 'react'
        import { motion } from 'framer-motion'
        import { X } from './Icons.jsx'

        function initialValues(entity, item) {
          const values = {}
          entity.fields.forEach((f) => {
            const v = item ? item[f.name] : undefined
            values[f.name] = v === undefined || v === null ? (f.input === 'checkbox' ? false : '') : v
          })
          return values
        }

        function toPayload(entity, values) {
          const body = {}
          entity.fields.forEach((f) => {
            const v = values[f.name]
            if (f.input === 'checkbox') body[f.name] = Boolean(v)
            else if (f.input === 'number') body[f.name] = v === '' ? null : Number(v)
            else body[f.name] = v === '' ? null : v
          })
          return body
        }

        export default function FormModal({ entity, item, onClose, onSave }) {
          const [values, setValues] = useState(() => initialValues(entity, item))
          const [saving, setSaving] = useState(false)

          const set = (name, value) => setValues((prev) => ({ ...prev, [name]: value }))

          const submit = async (e) => {
            e.preventDefault()
            setSaving(true)
            try {
              await onSave(toPayload(entity, values))
            } finally {
              setSaving(false)
            }
          }

          return (
            <motion.div
              className="overlay"
              initial={{ opacity: 0 }}
              animate={{ opacity: 1 }}
              exit={{ opacity: 0 }}
              onClick={onClose}
            >
              <motion.form
                className="modal glass"
                onSubmit={submit}
                onClick={(e) => e.stopPropagation()}
                initial={{ opacity: 0, scale: 0.85, y: 40 }}
                animate={{ opacity: 1, scale: 1, y: 0 }}
                exit={{ opacity: 0, scale: 0.9, y: 30 }}
                transition={{ type: 'spring', stiffness: 300, damping: 24 }}
              >
                <div className="modal-head">
                  <h3>{item ? 'Edit' : 'New'} {entity.name}</h3>
                  <button type="button" className="icon-btn" onClick={onClose} aria-label="Close">
                    <X />
                  </button>
                </div>

                <div className="fields">
                  {entity.fields.map((f, i) => (
                    <motion.label
                      key={f.name}
                      className={f.input === 'checkbox' ? 'field check' : 'field'}
                      initial={{ opacity: 0, y: 12 }}
                      animate={{ opacity: 1, y: 0 }}
                      transition={{ delay: 0.08 + i * 0.05 }}
                    >
                      <span>{f.label}</span>
                      {f.input === 'checkbox' ? (
                        <input
                          type="checkbox"
                          checked={Boolean(values[f.name])}
                          onChange={(e) => set(f.name, e.target.checked)}
                        />
                      ) : (
                        <input
                          type={f.input}
                          step={f.type === 'Double' ? 'any' : undefined}
                          value={values[f.name]}
                          placeholder={f.label}
                          onChange={(e) => set(f.name, e.target.value)}
                        />
                      )}
                    </motion.label>
                  ))}
                </div>

                <div className="modal-actions">
                  <button type="button" className="btn ghost" onClick={onClose}>Cancel</button>
                  <motion.button
                    type="submit"
                    className="btn primary"
                    whileHover={{ scale: 1.04 }}
                    whileTap={{ scale: 0.96 }}
                    disabled={saving}
                  >
                    {saving ? 'Saving...' : item ? 'Save changes' : 'Create'}
                  </motion.button>
                </div>
              </motion.form>
            </motion.div>
          )
        }
        """;

    static final String ENTITY_PANEL_JSX = """
        import { useCallback, useEffect, useMemo, useState } from 'react'
        import { motion, AnimatePresence, animate } from 'framer-motion'
        import { api } from '../api.js'
        import FormModal from './FormModal.jsx'
        import { Plus, Search, Pencil, Trash, Inbox } from './Icons.jsx'

        function CountUp({ value }) {
          const [shown, setShown] = useState(0)
          useEffect(() => {
            const controls = animate(shown, value, {
              duration: 0.8,
              ease: 'easeOut',
              onUpdate: (v) => setShown(Math.round(v)),
            })
            return () => controls.stop()
            // eslint-disable-next-line react-hooks/exhaustive-deps
          }, [value])
          return <>{shown}</>
        }

        function display(field, value) {
          if (value === null || value === undefined || value === '') return '-'
          if (field.input === 'checkbox') return value ? 'Yes' : 'No'
          return String(value)
        }

        export default function EntityPanel({ entity, notify }) {
          const [items, setItems] = useState([])
          const [loading, setLoading] = useState(true)
          const [error, setError] = useState('')
          const [query, setQuery] = useState('')
          const [editing, setEditing] = useState(null)
          const [modalOpen, setModalOpen] = useState(false)
          const [confirmId, setConfirmId] = useState(null)

          const load = useCallback(async () => {
            setLoading(true)
            setError('')
            try {
              setItems(await api.list(entity.plural))
            } catch (e) {
              setError('Cannot reach the Spring Boot backend on http://localhost:8080. Is it running?')
            } finally {
              setLoading(false)
            }
          }, [entity.plural])

          useEffect(() => {
            setQuery('')
            load()
          }, [load])

          const filtered = useMemo(() => {
            const q = query.trim().toLowerCase()
            if (!q) return items
            return items.filter((item) =>
              entity.fields.some((f) => String(item[f.name] ?? '').toLowerCase().includes(q))
            )
          }, [items, query, entity])

          const stats = useMemo(() => {
            const list = [
              { label: 'Total ' + entity.title, value: items.length },
              { label: 'Showing', value: filtered.length },
            ]
            const flag = entity.fields.find((f) => f.input === 'checkbox')
            const num = entity.fields.find((f) => f.input === 'number')
            if (flag) {
              list.push({ label: flag.label + ' (yes)', value: items.filter((i) => i[flag.name]).length })
            } else if (num) {
              const vals = items
                .map((i) => i[num.name])
                .filter((v) => v !== null && v !== undefined && v !== '')
                .map(Number)
              const avg = vals.length ? vals.reduce((a, b) => a + b, 0) / vals.length : 0
              list.push({ label: 'Average ' + num.label, value: Math.round(avg) })
            } else {
              list.push({ label: 'Fields', value: entity.fields.length })
            }
            return list
          }, [items, filtered, entity])

          const closeModal = () => {
            setModalOpen(false)
            setEditing(null)
          }

          const save = async (payload) => {
            try {
              if (editing && editing.id) {
                await api.update(entity.plural, editing.id, payload)
                notify(entity.name + ' updated')
              } else {
                await api.create(entity.plural, payload)
                notify(entity.name + ' created')
              }
              closeModal()
              await load()
            } catch (e) {
              notify('Save failed: ' + String(e.message).slice(0, 80), 'error')
            }
          }

          const remove = async (id) => {
            try {
              await api.remove(entity.plural, id)
              notify(entity.name + ' deleted')
              setConfirmId(null)
              await load()
            } catch (e) {
              notify('Delete failed', 'error')
            }
          }

          return (
            <div className="panel">
              <div className="stats">
                {stats.map((s, i) => (
                  <motion.div
                    key={s.label}
                    className="stat glass"
                    initial={{ opacity: 0, y: 20 }}
                    animate={{ opacity: 1, y: 0 }}
                    transition={{ delay: i * 0.08 }}
                    whileHover={{ y: -4 }}
                  >
                    <span className="stat-label">{s.label}</span>
                    <strong className="stat-value"><CountUp value={s.value} /></strong>
                  </motion.div>
                ))}
              </div>

              <div className="toolbar">
                <div className="search glass">
                  <Search />
                  <input
                    placeholder={'Search ' + entity.title.toLowerCase() + '...'}
                    value={query}
                    onChange={(e) => setQuery(e.target.value)}
                  />
                </div>
                <motion.button
                  className="btn primary"
                  whileHover={{ scale: 1.05 }}
                  whileTap={{ scale: 0.95 }}
                  onClick={() => {
                    setEditing(null)
                    setModalOpen(true)
                  }}
                >
                  <Plus /> Add {entity.name}
                </motion.button>
              </div>

              <div className="card glass">
                {error && (
                  <div className="error-box">
                    <span>{error}</span>
                    <button className="btn ghost" onClick={load}>Retry</button>
                  </div>
                )}

                {loading ? (
                  <div className="skeletons">
                    {[0, 1, 2, 3].map((n) => (
                      <div key={n} className="skeleton" style={{ animationDelay: n * 0.12 + 's' }} />
                    ))}
                  </div>
                ) : !error && filtered.length === 0 ? (
                  <motion.div className="empty" initial={{ opacity: 0 }} animate={{ opacity: 1 }}>
                    <motion.div animate={{ y: [0, -10, 0] }} transition={{ duration: 2.4, repeat: Infinity, ease: 'easeInOut' }}>
                      <Inbox />
                    </motion.div>
                    <p>{query ? 'Nothing matches your search.' : 'No ' + entity.title.toLowerCase() + ' yet. Add the first one!'}</p>
                  </motion.div>
                ) : (
                  !error && (
                    <div className="table-wrap">
                      <table>
                        <thead>
                          <tr>
                            <th>ID</th>
                            {entity.fields.map((f) => (
                              <th key={f.name}>{f.label}</th>
                            ))}
                            <th className="right">Actions</th>
                          </tr>
                        </thead>
                        <tbody>
                          <AnimatePresence initial={false}>
                            {filtered.map((item, i) => (
                              <motion.tr
                                key={item.id}
                                layout
                                initial={{ opacity: 0, x: -30 }}
                                animate={{ opacity: 1, x: 0 }}
                                exit={{ opacity: 0, x: 40 }}
                                transition={{ delay: Math.min(i, 10) * 0.03, type: 'spring', stiffness: 260, damping: 24 }}
                              >
                                <td className="muted">#{item.id}</td>
                                {entity.fields.map((f) => (
                                  <td key={f.name}>
                                    {f.input === 'checkbox' ? (
                                      <span className={'pill ' + (item[f.name] ? 'on' : 'off')}>{display(f, item[f.name])}</span>
                                    ) : (
                                      display(f, item[f.name])
                                    )}
                                  </td>
                                ))}
                                <td className="right">
                                  {confirmId === item.id ? (
                                    <span className="confirm">
                                      Delete?
                                      <button className="link danger" onClick={() => remove(item.id)}>Yes</button>
                                      <button className="link" onClick={() => setConfirmId(null)}>No</button>
                                    </span>
                                  ) : (
                                    <span className="row-actions">
                                      <motion.button
                                        className="icon-btn"
                                        whileHover={{ scale: 1.15 }}
                                        whileTap={{ scale: 0.9 }}
                                        aria-label="Edit"
                                        onClick={() => {
                                          setEditing(item)
                                          setModalOpen(true)
                                        }}
                                      >
                                        <Pencil />
                                      </motion.button>
                                      <motion.button
                                        className="icon-btn danger"
                                        whileHover={{ scale: 1.15 }}
                                        whileTap={{ scale: 0.9 }}
                                        aria-label="Delete"
                                        onClick={() => setConfirmId(item.id)}
                                      >
                                        <Trash />
                                      </motion.button>
                                    </span>
                                  )}
                                </td>
                              </motion.tr>
                            ))}
                          </AnimatePresence>
                        </tbody>
                      </table>
                    </div>
                  )
                )}
              </div>

              <AnimatePresence>
                {modalOpen && (
                  <FormModal key="modal" entity={entity} item={editing} onClose={closeModal} onSave={save} />
                )}
              </AnimatePresence>
            </div>
          )
        }
        """;

    static final String APP_JSX = """
        import { useCallback, useEffect, useState } from 'react'
        import { motion, AnimatePresence } from 'framer-motion'
        import { ENTITIES, PROJECT_TITLE } from './entities.js'
        import EntityPanel from './components/EntityPanel.jsx'
        import Toasts from './components/Toasts.jsx'
        import { Leaf, Sun, Moon } from './components/Icons.jsx'

        export default function App() {
          const [active, setActive] = useState(0)
          const [theme, setTheme] = useState(() => {
            try {
              return localStorage.getItem('theme') || 'dark'
            } catch (e) {
              return 'dark'
            }
          })
          const [toasts, setToasts] = useState([])

          useEffect(() => {
            document.documentElement.setAttribute('data-theme', theme)
            try {
              localStorage.setItem('theme', theme)
            } catch (e) {
              /* ignore */
            }
          }, [theme])

          const notify = useCallback((message, kind = 'success') => {
            const id = Date.now() + Math.random()
            setToasts((t) => [...t, { id, message, kind }])
            setTimeout(() => setToasts((t) => t.filter((x) => x.id !== id)), 3200)
          }, [])

          const entity = ENTITIES[active]

          return (
            <div className="app">
              <div className="bg" aria-hidden="true">
                <span className="blob b1" />
                <span className="blob b2" />
                <span className="blob b3" />
              </div>

              <motion.header
                className="topbar glass"
                initial={{ y: -60, opacity: 0 }}
                animate={{ y: 0, opacity: 1 }}
                transition={{ type: 'spring', stiffness: 120, damping: 16 }}
              >
                <div className="brand">
                  <motion.div
                    className="logo"
                    animate={{ rotate: [0, 8, -8, 0] }}
                    transition={{ duration: 5, repeat: Infinity, ease: 'easeInOut' }}
                  >
                    <Leaf />
                  </motion.div>
                  <div>
                    <h1>SpringBoot Agent</h1>
                    <p>by Vetrivel Balakrishnan</p>
                  </div>
                </div>
                <div className="project-name">{PROJECT_TITLE}</div>
                <button
                  className="icon-btn"
                  onClick={() => setTheme(theme === 'dark' ? 'light' : 'dark')}
                  aria-label="Toggle theme"
                >
                  <AnimatePresence mode="wait" initial={false}>
                    <motion.span
                      key={theme}
                      className="theme-icon"
                      initial={{ rotate: -90, opacity: 0 }}
                      animate={{ rotate: 0, opacity: 1 }}
                      exit={{ rotate: 90, opacity: 0 }}
                      transition={{ duration: 0.2 }}
                    >
                      {theme === 'dark' ? <Sun /> : <Moon />}
                    </motion.span>
                  </AnimatePresence>
                </button>
              </motion.header>

              <main className="layout">
                {!entity ? (
                  <div className="card glass empty">
                    <p>No entities found. Ask SpringBoot Agent to generate one first.</p>
                  </div>
                ) : (
                  <>
                    <nav className="tabs glass">
                      {ENTITIES.map((e, i) => (
                        <button
                          key={e.name}
                          className={'tab' + (i === active ? ' active' : '')}
                          onClick={() => setActive(i)}
                        >
                          {i === active && (
                            <motion.span
                              layoutId="tab-pill"
                              className="tab-pill"
                              transition={{ type: 'spring', stiffness: 400, damping: 32 }}
                            />
                          )}
                          <span className="tab-label">{e.title}</span>
                        </button>
                      ))}
                    </nav>

                    <AnimatePresence mode="wait">
                      <motion.section
                        key={entity.name}
                        initial={{ opacity: 0, y: 24 }}
                        animate={{ opacity: 1, y: 0 }}
                        exit={{ opacity: 0, y: -24 }}
                        transition={{ duration: 0.28 }}
                      >
                        <EntityPanel entity={entity} notify={notify} />
                      </motion.section>
                    </AnimatePresence>
                  </>
                )}
              </main>

              <footer className="footer">
                Built with <strong>SpringBoot Agent</strong> &middot; by Vetrivel Balakrishnan
              </footer>
              <Toasts toasts={toasts} />
            </div>
          )
        }
        """;

    static final String STYLES_CSS = """
        :root {
          --bg: #0a0f1f;
          --text: #eef1fb;
          --muted: #98a2c3;
          --glass: rgba(255, 255, 255, 0.06);
          --border: rgba(255, 255, 255, 0.12);
          --primary: #5eead4;
          --primary-2: #60a5fa;
          --accent: #c084fc;
          --danger: #fb7185;
          --ok: #4ade80;
          --on-primary: #06231f;
          --shadow: 0 18px 50px rgba(0, 0, 0, 0.4);
          color-scheme: dark;
        }

        [data-theme='light'] {
          --bg: #eef2ff;
          --text: #141a33;
          --muted: #5c6584;
          --glass: rgba(255, 255, 255, 0.72);
          --border: rgba(20, 26, 51, 0.1);
          --shadow: 0 18px 40px rgba(60, 70, 120, 0.18);
          color-scheme: light;
        }

        * { box-sizing: border-box; }

        html, body, #root { min-height: 100%; }

        body {
          margin: 0;
          font-family: 'Inter', system-ui, -apple-system, 'Segoe UI', sans-serif;
          background: var(--bg);
          color: var(--text);
          transition: background 0.4s ease, color 0.4s ease;
        }

        .app { position: relative; min-height: 100vh; padding: 20px 20px 70px; overflow-x: hidden; }

        /* animated background */
        .bg { position: fixed; inset: 0; z-index: 0; overflow: hidden; pointer-events: none; }
        .blob { position: absolute; border-radius: 50%; filter: blur(80px); opacity: 0.45; animation: float 18s ease-in-out infinite; }
        .b1 { width: 460px; height: 460px; background: var(--primary); top: -120px; left: -80px; }
        .b2 { width: 520px; height: 520px; background: var(--accent); bottom: -160px; right: -120px; animation-delay: -6s; }
        .b3 { width: 380px; height: 380px; background: var(--primary-2); top: 40%; left: 45%; animation-delay: -12s; opacity: 0.3; }
        [data-theme='light'] .blob { opacity: 0.35; }
        @keyframes float {
          0%, 100% { transform: translate(0, 0) scale(1); }
          33% { transform: translate(60px, -40px) scale(1.1); }
          66% { transform: translate(-50px, 50px) scale(0.95); }
        }

        .glass {
          background: var(--glass);
          border: 1px solid var(--border);
          backdrop-filter: blur(18px);
          -webkit-backdrop-filter: blur(18px);
          border-radius: 18px;
          box-shadow: var(--shadow);
        }

        .topbar, .layout, .footer { position: relative; z-index: 1; max-width: 1100px; margin: 0 auto; }

        /* top bar */
        .topbar { display: flex; align-items: center; gap: 16px; padding: 14px 20px; }
        .brand { display: flex; align-items: center; gap: 12px; }
        .logo {
          width: 44px; height: 44px; display: grid; place-items: center; border-radius: 14px;
          background: linear-gradient(135deg, var(--primary), var(--primary-2));
          color: var(--on-primary); box-shadow: 0 8px 24px rgba(94, 234, 212, 0.35);
        }
        .logo svg { width: 24px; height: 24px; }
        .brand h1 {
          margin: 0; font-size: 1.15rem; font-weight: 800; letter-spacing: -0.02em;
          background: linear-gradient(90deg, var(--primary), var(--primary-2), var(--accent), var(--primary));
          background-size: 200% auto; -webkit-background-clip: text; background-clip: text; color: transparent;
          animation: shine 6s linear infinite;
        }
        .brand p { margin: 2px 0 0; font-size: 0.78rem; color: var(--muted); }
        @keyframes shine { to { background-position: 200% center; } }
        .project-name {
          margin-left: auto; font-size: 0.8rem; color: var(--muted);
          padding: 6px 12px; border: 1px dashed var(--border); border-radius: 999px;
        }

        .icon-btn {
          display: inline-grid; place-items: center; width: 38px; height: 38px; border-radius: 12px;
          border: 1px solid var(--border); background: var(--glass); color: var(--text); cursor: pointer;
          transition: background 0.2s, border-color 0.2s, color 0.2s;
        }
        .icon-btn:hover { border-color: var(--primary); color: var(--primary); }
        .icon-btn.danger:hover { border-color: var(--danger); color: var(--danger); }
        .theme-icon { display: inline-grid; place-items: center; }

        /* layout */
        .layout { display: flex; flex-direction: column; gap: 18px; margin-top: 18px; }

        .tabs { display: flex; gap: 6px; padding: 6px; overflow-x: auto; }
        .tab {
          position: relative; border: 0; background: transparent; color: var(--muted);
          padding: 10px 18px; border-radius: 12px; cursor: pointer; font: inherit; font-weight: 600; white-space: nowrap;
          transition: color 0.2s;
        }
        .tab:hover { color: var(--text); }
        .tab.active { color: var(--on-primary); }
        .tab-pill {
          position: absolute; inset: 0; border-radius: 12px; z-index: 0;
          background: linear-gradient(135deg, var(--primary), var(--primary-2));
        }
        .tab-label { position: relative; z-index: 1; }

        .panel { display: flex; flex-direction: column; gap: 18px; }

        /* stats */
        .stats { display: grid; grid-template-columns: repeat(auto-fit, minmax(190px, 1fr)); gap: 14px; }
        .stat { padding: 18px 20px; display: flex; flex-direction: column; gap: 6px; }
        .stat-label { font-size: 0.8rem; color: var(--muted); font-weight: 500; }
        .stat-value {
          font-size: 2rem; font-weight: 800; letter-spacing: -0.03em;
          background: linear-gradient(90deg, var(--primary), var(--primary-2));
          -webkit-background-clip: text; background-clip: text; color: transparent;
        }

        /* toolbar */
        .toolbar { display: flex; gap: 12px; align-items: center; flex-wrap: wrap; }
        .search { display: flex; align-items: center; gap: 10px; padding: 0 14px; flex: 1; min-width: 220px; height: 46px; color: var(--muted); }
        .search input { flex: 1; border: 0; outline: 0; background: transparent; color: var(--text); font: inherit; }
        .search:focus-within { border-color: var(--primary); }

        .btn {
          display: inline-flex; align-items: center; gap: 8px; border: 1px solid var(--border);
          border-radius: 12px; padding: 0 18px; height: 46px; font: inherit; font-weight: 700; cursor: pointer;
          color: var(--text); background: var(--glass);
        }
        .btn.primary {
          border: 0; color: var(--on-primary);
          background: linear-gradient(135deg, var(--primary), var(--primary-2));
          box-shadow: 0 10px 26px rgba(96, 165, 250, 0.35);
        }
        .btn:disabled { opacity: 0.6; cursor: wait; }

        /* table */
        .card { padding: 8px; overflow: hidden; }
        .table-wrap { overflow-x: auto; }
        table { width: 100%; border-collapse: collapse; }
        th {
          text-align: left; font-size: 0.72rem; text-transform: uppercase; letter-spacing: 0.08em;
          color: var(--muted); padding: 14px 16px; font-weight: 600;
        }
        td { padding: 14px 16px; border-top: 1px solid var(--border); }
        tbody tr { transition: background 0.2s; }
        tbody tr:hover { background: rgba(127, 140, 255, 0.08); }
        .right { text-align: right; }
        .muted { color: var(--muted); }
        .row-actions { display: inline-flex; gap: 8px; }
        .pill { padding: 4px 12px; border-radius: 999px; font-size: 0.78rem; font-weight: 600; }
        .pill.on { background: rgba(74, 222, 128, 0.16); color: var(--ok); }
        .pill.off { background: rgba(152, 162, 195, 0.16); color: var(--muted); }
        .confirm { display: inline-flex; align-items: center; gap: 10px; font-size: 0.85rem; color: var(--muted); }
        .link { border: 0; background: transparent; color: var(--text); font: inherit; font-weight: 700; cursor: pointer; }
        .link.danger { color: var(--danger); }

        /* loading, empty, error */
        .skeletons { display: flex; flex-direction: column; gap: 10px; padding: 12px; }
        .skeleton {
          height: 46px; border-radius: 12px;
          background: linear-gradient(90deg, var(--glass), rgba(127, 140, 255, 0.18), var(--glass));
          background-size: 200% 100%; animation: shimmer 1.4s linear infinite;
        }
        @keyframes shimmer { to { background-position: -200% 0; } }
        .empty { display: flex; flex-direction: column; align-items: center; gap: 8px; padding: 46px 20px; color: var(--muted); text-align: center; }
        .error-box {
          display: flex; align-items: center; justify-content: space-between; gap: 12px; margin: 8px;
          padding: 14px 16px; border-radius: 12px; color: var(--danger);
          background: rgba(251, 113, 133, 0.12); border: 1px solid rgba(251, 113, 133, 0.4);
        }

        /* modal */
        .overlay {
          position: fixed; inset: 0; z-index: 20; display: grid; place-items: center; padding: 20px;
          background: rgba(5, 8, 20, 0.6); backdrop-filter: blur(6px);
        }
        .modal { width: min(460px, 100%); padding: 24px; }
        .modal-head { display: flex; align-items: center; justify-content: space-between; margin-bottom: 14px; }
        .modal-head h3 { margin: 0; font-size: 1.2rem; }
        .fields { display: flex; flex-direction: column; gap: 14px; max-height: 55vh; overflow-y: auto; padding: 4px; }
        .field { display: flex; flex-direction: column; gap: 6px; font-size: 0.82rem; color: var(--muted); font-weight: 600; }
        .field input {
          height: 44px; padding: 0 14px; border-radius: 12px; border: 1px solid var(--border);
          background: var(--glass); color: var(--text); font: inherit; outline: 0;
          transition: border-color 0.2s, box-shadow 0.2s;
        }
        .field input:focus { border-color: var(--primary); box-shadow: 0 0 0 4px rgba(94, 234, 212, 0.15); }
        .field.check { flex-direction: row; align-items: center; justify-content: space-between; }
        .field.check input { width: 22px; height: 22px; accent-color: var(--primary); }
        .modal-actions { display: flex; justify-content: flex-end; gap: 10px; margin-top: 20px; }

        /* toasts */
        .toasts { position: fixed; right: 20px; bottom: 20px; z-index: 30; display: flex; flex-direction: column; gap: 10px; }
        .toast {
          padding: 12px 18px; border-radius: 12px; font-weight: 600; font-size: 0.9rem;
          background: var(--glass); border: 1px solid var(--border); backdrop-filter: blur(16px); box-shadow: var(--shadow);
          border-left: 4px solid var(--ok);
        }
        .toast.error { border-left-color: var(--danger); }

        .footer { margin-top: 36px; text-align: center; font-size: 0.82rem; color: var(--muted); }
        .footer strong {
          background: linear-gradient(90deg, var(--primary), var(--primary-2), var(--accent));
          -webkit-background-clip: text; background-clip: text; color: transparent;
        }

        @media (max-width: 720px) {
          .project-name { display: none; }
          .topbar { padding: 12px 14px; }
          .topbar .icon-btn { margin-left: auto; }
          th, td { padding: 12px 10px; }
        }

        @media (prefers-reduced-motion: reduce) {
          *, *::before, *::after { animation-duration: 0.01ms !important; animation-iteration-count: 1 !important; transition-duration: 0.01ms !important; }
        }
        """;

    // ------------------------------------------------------------ DISPATCH

    // ---------------------------------------- SMART RUN, API TESTING, HINTS

    /** run_command wrapper: 'spring-boot:run' never ends, so start it in the background instead. */
    static String smartRun(String command) {
        if (command.contains("spring-boot:run")) {
            Matcher m = Pattern.compile("(?i)\\bcd\\s+\"?([\\w./\\\\-]+)\"?").matcher(command);
            if (m.find()) {
                String project = m.group(1).replace('\\', '/').replaceAll("^\\./", "").replaceAll("/+$", "");
                try {
                    if (Files.exists(safePath(project).resolve("pom.xml"))) {
                        return "NOTE: 'spring-boot:run' never ends, so it was started in the background instead.\n" + startServer(project);
                    }
                } catch (Exception ignored) { }
            }
            return "ERROR: do not run 'spring-boot:run' with run_command (it never ends). Call start_server(project) instead.";
        }
        return runCommand(command);
    }

    static String hint(String log) {
        if (log.contains("Port 8080 was already in use") || log.contains("Address already in use")) {
            return "\nCAUSE: port 8080 is already in use (an old server may still be running). Close it, then try again.\n";
        }
        if (log.contains("invalid target release") || (log.contains("release version") && log.contains("not supported"))) {
            return "\nCAUSE: your JDK is older than the project's Java version. Install JDK 17+ (java -version), "
                    + "or set AGENT_JAVA_VERSION to your JDK version before creating the project.\n";
        }
        if (log.contains("JAVA_HOME")) {
            return "\nCAUSE: JAVA_HOME is not set correctly. Point it to your JDK folder.\n";
        }
        if (log.contains("not recognized") || log.contains("not found")) {
            return "\nCAUSE: a program was not found (Java or the Maven wrapper is missing from PATH).\n";
        }
        return "";
    }

    static final String API_BASE = envOr("AGENT_API_BASE", "http://localhost:8080");

    static HttpResponse<String> http(String method, String url, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder().uri(URI.create(url)).timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json").header("Accept", "application/json");
        b.method(method.toUpperCase(), body == null || body.isBlank()
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    /** Simple HTTP tool (localhost only). Avoids curl quoting problems with JSON in Windows cmd. */
    static String httpRequest(String method, String url, String body) {
        try {
            URI uri = URI.create(url);
            String host = uri.getHost();
            if (!"http".equalsIgnoreCase(uri.getScheme()) || uri.getRawUserInfo() != null
                    || uri.getRawFragment() != null || host == null
                    || !(host.equalsIgnoreCase("localhost") || host.equals("127.0.0.1"))) {
                return "ERROR: only HTTP URLs whose host is exactly localhost or 127.0.0.1 are allowed.";
            }
            String verb = (method == null || method.isBlank() ? "GET" : method.trim()).toUpperCase(Locale.ROOT);
            if (!Set.of("GET", "POST", "PUT", "DELETE").contains(verb)) {
                return "ERROR: method must be GET, POST, PUT or DELETE.";
            }
            HttpResponse<String> r = http(verb, uri.toString(), body);
            String text = r.body() == null ? "" : r.body();
            return "HTTP " + r.statusCode() + "\n" + (text.length() > 3000 ? text.substring(0, 3000) + "\n...[truncated]" : text);
        } catch (java.net.ConnectException e) {
            return "ERROR: cannot connect. Is the server running? Call start_server first.";
        } catch (Exception e) {
            return "ERROR: " + e;
        }
    }

    static List<Map<String, Object>> scanEntities(Path srcDir) throws IOException {
        List<Map<String, Object>> entities = new ArrayList<>();
        Path modelDir = safeResolve(srcDir.resolve("model"));
        if (!Files.isDirectory(modelDir)) return entities;
        Pattern fieldPattern = Pattern.compile("(?m)^\\s*private\\s+(String|Integer|Long|Double|Boolean|LocalDate)\\s+(\\w+)\\s*;");
        Pattern mapping = Pattern.compile("@RequestMapping\\(\"/api/([^\"]+)\"\\)");
        List<Path> models;
        try (Stream<Path> s = Files.list(modelDir)) {
            models = s.filter(p -> p.toString().endsWith(".java") && !Files.isSymbolicLink(p)
                    && Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)).sorted().collect(Collectors.toList());
        }
        for (Path m : models) {
            String entity = m.getFileName().toString().replace(".java", "");
            List<String[]> fields = new ArrayList<>();
            Matcher fm = fieldPattern.matcher(Files.readString(m, StandardCharsets.UTF_8));
            while (fm.find()) if (!fm.group(2).equals("id")) fields.add(new String[]{fm.group(1), fm.group(2)});
            if (fields.isEmpty()) continue;
            String plural = plural(entity);
            Path ctl = safeResolve(srcDir.resolve("controller/" + entity + "Controller.java"));
            if (Files.exists(ctl)) {
                Matcher mm = mapping.matcher(Files.readString(ctl, StandardCharsets.UTF_8));
                if (mm.find()) plural = mm.group(1);
            }
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("name", entity);
            e.put("plural", plural);
            e.put("fields", fields);
            entities.add(e);
        }
        return entities;
    }

    @SuppressWarnings("unchecked")
    static String sampleJson(Map<String, Object> entity, int n) {
        JsonObject o = new JsonObject();
        for (String[] f : (List<String[]>) entity.get("fields")) {
            String type = f[0], name = f[1], lower = name.toLowerCase();
            switch (type) {
                case "Integer": case "Long": o.addProperty(name, 20 + n); break;
                case "Double":  o.addProperty(name, 1000.5 + n); break;
                case "Boolean": o.addProperty(name, n % 2 == 1); break;
                case "LocalDate": o.addProperty(name, "2024-01-1" + n); break;
                default:
                    if (lower.contains("email")) o.addProperty(name, "sample" + n + "@example.com");
                    else if (lower.contains("phone") || lower.contains("mobile")) o.addProperty(name, "98765432" + (10 + n));
                    else o.addProperty(name, label(name) + " " + n);
            }
        }
        return o.toString();
    }

    /** Tests create / list / get / update / delete for every entity of the project. */
    static String testAllApis(String project) {
        try {
            Path proj = safePath(project);
            String[] base = findBasePackage(proj);
            if (base == null) return "ERROR: no Spring Boot project found in '" + project + "'.";
            List<Map<String, Object>> entities = scanEntities(Paths.get(base[1]));
            if (entities.isEmpty()) return "ERROR: no entities found. Call generate_crud first.";

            StringBuilder out = new StringBuilder();
            int passed = 0, total = 0;
            for (Map<String, Object> e : entities) {
                String name = (String) e.get("name");
                String url = API_BASE + "/api/" + e.get("plural");
                out.append("== ").append(name).append(" (").append(url).append(")\n");
                HttpResponse<String> r;
                try {
                    r = http("POST", url, sampleJson(e, 1));
                } catch (java.net.ConnectException ex) {
                    return "ERROR: the backend is not running on " + API_BASE + ". Call start_server(\"" + project + "\") first.";
                }
                boolean ok = r.statusCode() == 200 || r.statusCode() == 201;
                total++;
                if (ok) passed++;
                String id = "";
                if (ok) {
                    try { id = JsonParser.parseString(r.body()).getAsJsonObject().get("id").getAsString(); } catch (Exception ignored) { }
                }
                out.append(ok ? "[PASS] " : "[FAIL] ").append("POST   -> ").append(r.statusCode())
                   .append(ok ? " (id=" + id + ")" : " " + tail(String.valueOf(r.body()), 300)).append('\n');
                if (!ok || id.isEmpty()) {
                    out.append("       skipped the other checks for ").append(name).append('\n');
                    continue;
                }
                String[][] steps = {
                        {"GET all", "GET", url, null, "200"},
                        {"GET one", "GET", url + "/" + id, null, "200"},
                        {"PUT   ", "PUT", url + "/" + id, sampleJson(e, 2), "200"},
                        {"DELETE", "DELETE", url + "/" + id, null, "204"},
                        {"GET deleted", "GET", url + "/" + id, null, "404"}};
                for (String[] s : steps) {
                    HttpResponse<String> sr = http(s[1], s[2], s[3]);
                    boolean good = String.valueOf(sr.statusCode()).equals(s[4]);
                    total++;
                    if (good) passed++;
                    out.append(good ? "[PASS] " : "[FAIL] ").append(s[0]).append(" -> ").append(sr.statusCode())
                       .append(good ? "" : " (expected " + s[4] + ") " + tail(String.valueOf(sr.body()), 200)).append('\n');
                }
            }
            return out.append("RESULT: ").append(passed).append("/").append(total).append(" checks passed.").toString();
        } catch (Exception ex) {
            return "ERROR: " + ex;
        }
    }

    // ------------------------------------------ PROJECT NAME RESOLUTION

    static String currentTask = "";

    static List<String> listProjects() {
        List<String> names = new ArrayList<>();
        try (Stream<Path> s = Files.list(WORKSPACE)) {
            s.filter(p -> Files.isDirectory(p) && Files.exists(p.resolve("pom.xml")))
             .map(p -> p.getFileName().toString()).sorted().forEach(names::add);
        } catch (IOException ignored) { }
        return names;
    }

    static String projectsInfo() {
        List<String> p = listProjects();
        return p.isEmpty()
                ? "\nThere are no projects in the workspace yet.\n"
                : "\nExisting projects in the workspace (use these exact folder names; never write the word PROJECT): "
                  + String.join(", ", p) + "\n";
    }

    static String norm(String s) { return s.toLowerCase().replaceAll("[^a-z0-9]", ""); }

    /** Turns the model's project argument (maybe a placeholder like PROJECT) into a real folder name, or null. */
    static String resolveProject(String arg) {
        List<String> projects = listProjects();
        String a = arg == null ? "" : arg.trim().replace('\\', '/').replaceAll("^\\./", "").replaceAll("/+$", "");
        if (projects.contains(a)) return a;
        String na = norm(a);
        for (String p : projects) if (!na.isEmpty() && norm(p).equals(na)) return p;
        if (na.length() >= 3) {
            List<String> partial = new ArrayList<>();
            for (String p : projects) if (norm(p).contains(na)) partial.add(p);
            if (partial.size() == 1) return partial.get(0);
        }
        if (projects.size() == 1) return projects.get(0);
        String t = norm(currentTask);
        List<String> mentioned = new ArrayList<>();
        for (String p : projects) {
            String n = norm(p), core = n.endsWith("api") ? n.substring(0, n.length() - 3) : n;
            if (t.contains(n) || (core.length() >= 4 && t.contains(core))) mentioned.add(p);
        }
        return mentioned.size() == 1 ? mentioned.get(0) : null;
    }

    /** Fixes 'cd <wrong-folder>' in a command (for example 'cd PROJECT && ...'). */
    static String fixCommand(String command) {
        Matcher m = Pattern.compile("(?i)\\bcd\\s+\"?([\\w./\\\\-]+)").matcher(command);
        if (m.find()) {
            String dir = m.group(1).replace('\\', '/');
            String first = dir.split("/")[0];
            try {
                if (!first.isEmpty() && !first.equals(".") && !first.equals("..") && !Files.exists(safePath(first))) {
                    String real = resolveProject(first);
                    if (real != null) {
                        return command.substring(0, m.start(1)) + real + dir.substring(first.length()) + command.substring(m.end(1));
                    }
                }
            } catch (Exception ignored) { }
        }
        return command;
    }

    static String str(JsonObject o, String key) {
        return o != null && o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : "";
    }

    static String callTool(String name, JsonObject a) {
        if (a.has("project")) {
            String real = resolveProject(str(a, "project"));
            if (real == null) {
                List<String> existing = listProjects();
                return "ERROR: unknown project '" + str(a, "project") + "'. Existing projects: "
                        + (existing.isEmpty() ? "(none yet - call create_spring_boot_project first)" : String.join(", ", existing))
                        + ". Use one of these exact names.";
            }
            a.addProperty("project", real);
        }
        switch (name) {
            case "list_files":                 return listFiles(str(a, "directory"));
            case "read_file":                  return readFile(str(a, "path"));
            case "write_file":                 return writeFile(str(a, "path"), str(a, "content"));
            case "edit_file":                  return editFile(str(a, "path"), str(a, "old_text"), str(a, "new_text"));
            case "run_command":                return smartRun(fixCommand(str(a, "command")));
            case "test_all_apis":              return testAllApis(str(a, "project"));
            case "http_request":               return httpRequest(str(a, "method"), str(a, "url"), str(a, "body"));
            case "create_spring_boot_project": return createSpringBootProject(str(a, "name"), str(a, "dependencies"));
            case "generate_crud":              return generateCrud(str(a, "project"), str(a, "entity"), str(a, "fields"));
            case "start_server":               return startServer(str(a, "project"));
            case "stop_server":                return stopServer();
            case "generate_react_frontend":    return generateReactFrontend(str(a, "project"));
            case "start_frontend":             return startFrontend(str(a, "project"));
            default:                           return "ERROR: unknown tool " + name;
        }
    }

    // ------------------------------------------------- TOOL DECLARATIONS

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
        JsonArray t = new JsonArray();
        t.add(tool("create_spring_boot_project",
                "Create a new Spring Boot Maven project (downloaded from start.spring.io) inside the workspace.",
                params("name", "Project folder name, lowercase, e.g. student-api",
                       "dependencies", "Comma separated Spring Initializr ids. Default: web,data-jpa,h2. Others: validation, mysql, postgresql, lombok, security."),
                List.of("name")));
        t.add(tool("generate_crud",
                "Generate Entity, Repository, Service and REST Controller (full CRUD) for an entity in an existing Spring Boot project.",
                params("project", "Project folder name created earlier",
                       "entity", "Entity class name, singular, e.g. Student",
                       "fields", "Comma separated name:Type pairs, e.g. name:String,age:Integer,email:String. Types: String, Integer, Long, Double, Boolean, LocalDate. Do not include id."),
                List.of("project", "entity", "fields")));
        t.add(tool("list_files", "List files and folders in a workspace directory (hides target/.git).",
                params("directory", "Folder relative to the workspace, \".\" for the root"), List.of()));
        t.add(tool("read_file", "Read a text file from the workspace.",
                params("path", "File path relative to the workspace"), List.of("path")));
        t.add(tool("write_file", "Create a NEW file (or fully overwrite one) in the workspace.",
                params("path", "File path relative to the workspace", "content", "Full file content"),
                List.of("path", "content")));
        t.add(tool("edit_file", "Replace one exact piece of text in an existing file. old_text must match exactly once.",
                params("path", "File path relative to the workspace", "old_text", "Exact existing text to replace", "new_text", "Replacement text"),
                List.of("path", "old_text", "new_text")));
        t.add(tool("run_command", "Run a shell command in the workspace (builds, tests, curl). User approves each command. Never use for spring-boot:run.",
                params("command", "Command, e.g. cd student-api && " + MVN + " -q -DskipTests package"), List.of("command")));
        t.add(tool("start_server", "Start the Spring Boot app in the background and wait until it is running. Returns the startup log.",
                params("project", "Project folder name"), List.of("project")));
        t.add(tool("generate_react_frontend",
                "Generate an animated React UI (Vite + Framer Motion, dark/light theme, tables, forms, toasts) for all entities of a Spring Boot project. Creates PROJECT/frontend.",
                params("project", "Project folder name (must already have entities from generate_crud)"), List.of("project")));
        t.add(tool("test_all_apis",
                "Automatically test every REST endpoint (create, list, get, update, delete) of every entity in a running Spring Boot project and report PASS/FAIL. Run start_server first.",
                params("project", "Project folder name"), List.of("project")));
        t.add(tool("http_request", "Send one HTTP request to the running app (localhost only), e.g. GET http://localhost:8080/api/employees.",
                params("method", "GET, POST, PUT or DELETE", "url", "Full URL starting with http://localhost", "body", "JSON body for POST/PUT (optional)"),
                List.of("method", "url")));
        t.add(tool("start_frontend", "Start the React dev server (npm run dev) in the background. Run npm install in PROJECT/frontend first.",
                params("project", "Project folder name"), List.of("project")));
        t.add(tool("stop_server", "Stop the Spring Boot backend and the React frontend started by this agent. Only use when the user asks to stop.", params(), List.of()));
        return t;
    }

    // ------------------------------------------------- AI PROVIDERS (OLLAMA + GROQ)

    /** Picks the model for the current provider. */
    static String pickModel() throws Exception {
        if (isGroq()) {
            if (groqKey.isEmpty()) throw new IllegalStateException(
                    "GROQ_API_KEY is not set. Get a free key at https://console.groq.com/keys");
            return groqModel;
        }
        String wanted = ollamaModel;
        if (wanted != null && !wanted.isBlank()) return wanted;
        List<String> chat = ollamaModels();
        if (chat.isEmpty()) throw new IllegalStateException("No chat models installed. Run: ollama pull qwen3:4b");
        for (String n : chat) if (n.equals("qwen3:4b")) return ollamaModel = n;
        return ollamaModel = chat.get(0);
    }

    static List<String> ollamaModels() throws Exception {
        HttpResponse<String> resp = HTTP.send(
                HttpRequest.newBuilder().uri(URI.create(BASE_URL + "/api/tags")).timeout(Duration.ofSeconds(5)).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        JsonArray models = JsonParser.parseString(resp.body()).getAsJsonObject().getAsJsonArray("models");
        List<String> chat = new ArrayList<>();
        if (models != null) {
            for (JsonElement m : models) {
                String n = m.getAsJsonObject().get("name").getAsString();
                if (!n.contains("embed") && !n.contains("moondream") && !n.contains("llava")) chat.add(n);
            }
        }
        return chat;
    }

    static List<String> groqModels() throws Exception {
        if (groqKey.isEmpty()) throw new IllegalStateException("no key");
        HttpResponse<String> resp = HTTP.send(
                HttpRequest.newBuilder().uri(URI.create(GROQ_URL + "/models")).timeout(Duration.ofSeconds(8))
                        .header("Authorization", "Bearer " + groqKey).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) throw new IOException("Groq returned " + resp.statusCode());
        JsonArray data = JsonParser.parseString(resp.body()).getAsJsonObject().getAsJsonArray("data");
        List<String> out = new ArrayList<>();
        if (data != null) {
            for (JsonElement m : data) {
                JsonObject o = m.getAsJsonObject();
                String id = str(o, "id");
                if (o.has("active") && !o.get("active").isJsonNull() && !o.get("active").getAsBoolean()) continue;
                if (id.isEmpty() || id.matches("(?i).*(whisper|guard|tts|orpheus|playai|distil|compound).*")) continue;
                out.add(id);
            }
        }
        Collections.sort(out);
        return out;
    }

    /** Sends the conversation to the current provider. Returns one assistant message in a common shape:
     *  {role, content, tool_calls:[{id, function:{name, arguments:{...}}}]} */
    static JsonObject callModel(JsonArray messages) throws Exception {
        JsonObject msg = isGroq() ? callGroq(messages) : callOllama(messages);
        // give every tool call an id, so tool results can be matched to it (Groq needs this)
        if (msg.has("tool_calls") && msg.get("tool_calls").isJsonArray()) {
            for (JsonElement c : msg.getAsJsonArray("tool_calls")) {
                JsonObject call = c.getAsJsonObject();
                if (str(call, "id").isEmpty()) call.addProperty("id", "call_" + callIds.incrementAndGet());
            }
        }
        if (!msg.has("content") || msg.get("content").isJsonNull()) msg.addProperty("content", "");
        return msg;
    }

    static JsonObject callOllama(JsonArray messages) throws Exception {
        JsonObject body = new JsonObject();
        body.addProperty("model", model);
        body.add("messages", messages);
        body.add("tools", toolDeclarations());
        body.addProperty("stream", false);
        body.addProperty("think", THINK);
        JsonObject options = new JsonObject();
        options.addProperty("num_ctx", NUM_CTX);
        options.addProperty("temperature", 0.2);
        body.add("options", options);

        HttpResponse<String> resp = HTTP.send(
                HttpRequest.newBuilder().uri(URI.create(BASE_URL + "/api/chat")).timeout(Duration.ofMinutes(20))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body), StandardCharsets.UTF_8)).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) {
            throw new IOException("Ollama error " + resp.statusCode() + ": " + resp.body()
                    + "\n(If it says the model does not support tools, use qwen3:4b or qwen2.5-coder.)");
        }
        return JsonParser.parseString(resp.body()).getAsJsonObject().getAsJsonObject("message");
    }

    // ---- Groq (OpenAI-compatible API: https://console.groq.com/docs/tool-use)

    static JsonObject callGroq(JsonArray messages) throws Exception {
        if (groqKey.isEmpty()) {
            throw new IOException("Groq API key is missing. Get a free key at https://console.groq.com/keys, "
                    + "then set GROQ_API_KEY (or click 'Groq key' in the web page).");
        }
        int budget = GROQ_MAX_CHARS;
        int toolFailures = 0, rateWaits = 0;
        while (true) {
            if (cancel) throw new IOException("Stopped.");
            JsonObject body = new JsonObject();
            body.addProperty("model", model);
            body.add("messages", toGroqMessages(messages, budget));
            body.add("tools", toolDeclarations());
            body.addProperty("tool_choice", "auto");
            body.addProperty("temperature", 0.2);
            body.addProperty("max_completion_tokens", 4096);
            if (model != null && model.startsWith("openai/gpt-oss")) body.addProperty("reasoning_effort", THINK ? "medium" : "low");

            HttpResponse<String> resp = HTTP.send(
                    HttpRequest.newBuilder().uri(URI.create(GROQ_URL + "/chat/completions")).timeout(Duration.ofMinutes(5))
                            .header("Content-Type", "application/json")
                            .header("Authorization", "Bearer " + groqKey)
                            .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body), StandardCharsets.UTF_8)).build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int code = resp.statusCode();
            String text = resp.body() == null ? "" : resp.body();

            if (code == 200) {
                JsonObject root = JsonParser.parseString(text).getAsJsonObject();
                JsonArray choices = root.getAsJsonArray("choices");
                if (choices == null || choices.size() == 0) throw new IOException("Groq returned no answer: " + tail(text, 500));
                return fromGroqMessage(choices.get(0).getAsJsonObject().getAsJsonObject("message"));
            }
            String err = groqError(text);
            if (code == 401 || code == 403) {
                throw new IOException("Groq rejected the API key (" + code + "). Check GROQ_API_KEY. "
                        + "Create a new key at https://console.groq.com/keys\n" + err);
            }
            if (code == 404 || err.contains("model_not_found") || err.contains("decommissioned")) {
                throw new IOException("Groq model '" + model + "' is not available. Pick another model in the list "
                        + "(for example " + GROQ_DEFAULT_MODEL + ").\n" + err);
            }
            if (code == 413 || err.contains("context_length") || err.contains("too large") || err.contains("reduce the length")) {
                if (budget > 6000) {
                    budget /= 2;
                    emit("info", "[Groq: request too large, sending a shorter history]");
                    continue;
                }
                throw new IOException("Groq: the request is too large even after shortening. Press 'New chat'.\n" + err);
            }
            if (code == 429) {
                // Per-minute limits clear quickly, so wait. Daily limits do not: report them straight away.
                if (err.contains("per day") || err.contains("(TPD)") || err.contains("(RPD)") || rateWaits >= 4) {
                    throw new IOException("Groq rate limit reached. Wait a while, pick a smaller/different model, "
                            + "or switch to Ollama.\n" + err);
                }
                int wait = retryAfterSeconds(resp, err);
                rateWaits++;
                emit("info", "[Groq rate limit - waiting " + wait + " s before retrying]");
                for (int s = 0; s < wait && !cancel; s++) Thread.sleep(1000);
                continue;
            }
            if (code == 400 && err.contains("tool_use_failed") && toolFailures < 2) {
                // the model wrote a broken tool call; asking again usually works
                toolFailures++;
                emit("info", "[Groq: the model wrote an invalid tool call - retrying]");
                continue;
            }
            if (code >= 500 && toolFailures < 2) {
                toolFailures++;
                Thread.sleep(2000);
                continue;
            }
            throw new IOException("Groq error " + code + ": " + err);
        }
    }

    static String groqError(String body) {
        try {
            JsonObject e = JsonParser.parseString(body).getAsJsonObject().getAsJsonObject("error");
            if (e != null) {
                String msg = str(e, "message"), c = str(e, "code");
                return (c.isEmpty() ? "" : "[" + c + "] ") + msg;
            }
        } catch (Exception ignored) { }
        return tail(body, 800);
    }

    static int retryAfterSeconds(HttpResponse<String> resp, String err) {
        try {
            String h = resp.headers().firstValue("retry-after").orElse("");
            if (!h.isBlank()) return Math.max(1, Math.min(90, (int) Math.ceil(Double.parseDouble(h.trim()))));
        } catch (Exception ignored) { }
        Matcher m = Pattern.compile("try again in (?:(\\d+)m)?([\\d.]+)s").matcher(err);
        if (m.find()) {
            double sec = Double.parseDouble(m.group(2)) + (m.group(1) == null ? 0 : 60 * Integer.parseInt(m.group(1)));
            return Math.max(1, Math.min(90, (int) Math.ceil(sec)));
        }
        return 10;
    }

    /** Groq answer -> common shape (tool arguments become a JSON object). */
    static JsonObject fromGroqMessage(JsonObject m) {
        JsonObject out = new JsonObject();
        out.addProperty("role", "assistant");
        out.addProperty("content", m.has("content") && !m.get("content").isJsonNull() ? m.get("content").getAsString() : "");
        if (m.has("tool_calls") && m.get("tool_calls").isJsonArray()) {
            JsonArray calls = new JsonArray();
            for (JsonElement el : m.getAsJsonArray("tool_calls")) {
                JsonObject c = el.getAsJsonObject();
                JsonObject fn = c.getAsJsonObject("function");
                if (fn == null) continue;
                JsonObject args = new JsonObject();
                JsonElement a = fn.get("arguments");
                try {
                    if (a != null && a.isJsonObject()) args = a.getAsJsonObject();
                    else if (a != null && !a.isJsonNull() && !a.getAsString().isBlank()) {
                        JsonElement parsed = JsonParser.parseString(a.getAsString());
                        if (parsed.isJsonObject()) args = parsed.getAsJsonObject();
                    }
                } catch (Exception ignored) { /* broken arguments: the tool will report missing values */ }
                JsonObject f = new JsonObject();
                f.addProperty("name", str(fn, "name"));
                f.add("arguments", args);
                JsonObject call = new JsonObject();
                if (!str(c, "id").isEmpty()) call.addProperty("id", str(c, "id"));
                call.add("function", f);
                calls.add(call);
            }
            if (calls.size() > 0) out.add("tool_calls", calls);
        }
        return out;
    }

    /** Our history -> Groq/OpenAI format. Old tool results are shortened so requests stay inside Groq's free limits. */
    static JsonArray toGroqMessages(JsonArray history, int budget) {
        // 1. convert, keeping every tool call paired with exactly one tool result
        List<JsonObject> list = new ArrayList<>();
        Set<String> waiting = new LinkedHashSet<>();
        for (JsonElement el : history) {
            JsonObject m = el.getAsJsonObject();
            String role = str(m, "role");
            String content = m.has("content") && !m.get("content").isJsonNull() ? m.get("content").getAsString() : "";
            if (!role.equals("tool")) closeOpenCalls(list, waiting);
            switch (role) {
                case "system": case "user": {
                    JsonObject o = new JsonObject();
                    o.addProperty("role", role);
                    o.addProperty("content", content);
                    list.add(o);
                    break;
                }
                case "assistant": {
                    JsonObject o = new JsonObject();
                    o.addProperty("role", "assistant");
                    JsonArray calls = new JsonArray();
                    if (m.has("tool_calls") && m.get("tool_calls").isJsonArray()) {
                        for (JsonElement ce : m.getAsJsonArray("tool_calls")) {
                            JsonObject c = ce.getAsJsonObject();
                            JsonObject fn = c.getAsJsonObject("function");
                            if (fn == null) continue;
                            String id = str(c, "id").isEmpty() ? "call_" + callIds.incrementAndGet() : str(c, "id");
                            c.addProperty("id", id);
                            JsonElement args = fn.get("arguments");
                            JsonObject f = new JsonObject();
                            f.addProperty("name", str(fn, "name"));
                            f.addProperty("arguments", args == null || args.isJsonNull() ? "{}"
                                    : args.isJsonObject() ? args.toString() : args.getAsString());
                            JsonObject call = new JsonObject();
                            call.addProperty("id", id);
                            call.addProperty("type", "function");
                            call.add("function", f);
                            calls.add(call);
                            waiting.add(id);
                        }
                    }
                    if (calls.size() > 0) {
                        if (content.isBlank()) o.add("content", JsonNull.INSTANCE); else o.addProperty("content", content);
                        o.add("tool_calls", calls);
                    } else {
                        o.addProperty("content", content.isBlank() ? "(no answer)" : content);
                    }
                    list.add(o);
                    break;
                }
                case "tool": {
                    String id = str(m, "tool_call_id");
                    if (!waiting.remove(id)) {
                        if (waiting.isEmpty()) break;            // orphan result: drop it
                        id = waiting.iterator().next();          // old message without an id: pair with the next open call
                        waiting.remove(id);
                    }
                    JsonObject o = new JsonObject();
                    o.addProperty("role", "tool");
                    o.addProperty("tool_call_id", id);
                    o.addProperty("content", content);
                    list.add(o);
                    break;
                }
                default: break;
            }
        }
        closeOpenCalls(list, waiting);

        // 2. shorten: older tool results get cut hard, the newest ones lightly
        int keepFull = Math.max(0, list.size() - 6);
        for (int k = 1; k < list.size(); k++) {
            JsonObject o = list.get(k);
            if (!str(o, "role").equals("tool")) continue;
            String c = str(o, "content");
            int max = k < keepFull ? 700 : 6000;
            if (c.length() > max) o.addProperty("content", c.substring(0, max) + "\n...[shortened]");
        }
        // 3. still too big? drop the oldest turns (whole user turns, so tool pairs stay intact)
        while (size(list) > budget) {
            int next = -1;
            for (int k = 2; k < list.size(); k++) if (str(list.get(k), "role").equals("user")) { next = k; break; }
            if (next < 0) break;
            list.subList(1, next).clear();
        }
        if (size(list) > budget) {   // one long task: cut every tool result except the newest
            for (int k = 1; k < list.size() - 1; k++) {
                JsonObject o = list.get(k);
                String c = str(o, "content");
                if (str(o, "role").equals("tool") && c.length() > 700) o.addProperty("content", c.substring(0, 700) + "\n...[shortened]");
            }
        }
        JsonArray out = new JsonArray();
        list.forEach(out::add);
        return out;
    }

    static void closeOpenCalls(List<JsonObject> list, Set<String> waiting) {
        for (String id : waiting) {
            JsonObject o = new JsonObject();
            o.addProperty("role", "tool");
            o.addProperty("tool_call_id", id);
            o.addProperty("content", "(no result - the step was stopped)");
            list.add(o);
        }
        waiting.clear();
    }

    static int size(List<JsonObject> list) {
        int n = 0;
        for (JsonObject o : list) n += o.toString().length();
        return n;
    }

    // ================================================================== WEB UI

    static boolean webMode = false;
    static volatile boolean autoApprove = AUTO_APPROVE;
    static volatile boolean busy = false;
    static volatile boolean cancel = false;
    static int webPort = 0;
    static final String TOKEN = UUID.randomUUID().toString().replace("-", "");
    static final List<JsonObject> events = new CopyOnWriteArrayList<>();
    static final int MAX_WEB_EVENTS = 2000;
    static final AtomicInteger eventSequence = new AtomicInteger();
    static final Map<Integer, CompletableFuture<Boolean>> approvals = new ConcurrentHashMap<>();
    static final AtomicInteger approvalIds = new AtomicInteger();
    static JsonArray webMessages = new JsonArray();

    static synchronized void addEvent(JsonObject e) {
        e.addProperty("id", eventSequence.incrementAndGet());
        events.add(e);
        while (events.size() > MAX_WEB_EVENTS) events.remove(0);
    }

    /** One place for everything the agent reports: prints in console mode, queues for the browser in web mode. */
    static void emit(String type, String text) {
        if (!webMode) {
            switch (type) {
                case "thinking": System.out.println("[thinking...]"); break;
                case "tool":     System.out.println("[tool] " + text); break;
                case "result":   System.out.println("       -> " + abbreviate(text.replace('\n', ' '))); break;
                case "agent":    System.out.println("\nAgent> " + text + "\n"); break;
                default:         System.out.println(text);
            }
            return;
        }
        JsonObject e = new JsonObject();
        e.addProperty("type", type);
        e.addProperty("text", "result".equals(type) ? tail(text, 3000) : text);
        addEvent(e);
    }

    static boolean webApprove(String what) {
        int id = approvalIds.incrementAndGet();
        CompletableFuture<Boolean> f = new CompletableFuture<>();
        approvals.put(id, f);
        JsonObject e = new JsonObject();
        e.addProperty("type", "approval");
        e.addProperty("text", what);
        e.addProperty("approvalId", id);
        addEvent(e);
        boolean allow;
        try {
            allow = f.get(15, TimeUnit.MINUTES);
        } catch (Exception ex) {
            allow = false;
        }
        approvals.remove(id);
        JsonObject d = new JsonObject();
        d.addProperty("type", "approval_done");
        d.addProperty("text", "");
        d.addProperty("approvalId", id);
        d.addProperty("allow", allow);
        addEvent(d);
        return allow;
    }

    static void reply(HttpExchange x, int code, String contentType, byte[] body) throws IOException {
        x.getResponseHeaders().set("Content-Type", contentType);
        x.getResponseHeaders().set("Cache-Control", "no-store");
        x.sendResponseHeaders(code, body.length == 0 ? -1 : body.length);
        if (body.length > 0) {
            try (OutputStream o = x.getResponseBody()) { o.write(body); }
        }
        x.close();
    }

    static void json(HttpExchange x, int code, JsonElement el) throws IOException {
        reply(x, code, "application/json; charset=utf-8", GSON.toJson(el).getBytes(StandardCharsets.UTF_8));
    }

    static String queryParam(String query, String key) {
        if (query == null) return "";
        for (String kv : query.split("&")) {
            int i = kv.indexOf('=');
            if (i > 0 && kv.substring(0, i).equals(key)) return URLDecoder.decode(kv.substring(i + 1), StandardCharsets.UTF_8);
        }
        return "";
    }

    static JsonObject listModels() {
        JsonObject out = new JsonObject();
        JsonArray arr = new JsonArray();
        boolean ok = false;
        try {
            for (String n : isGroq() ? groqModels() : ollamaModels()) arr.add(n);
            ok = true;
        } catch (Exception ignored) { }
        if (isGroq() && arr.size() == 0) GROQ_FALLBACK_MODELS.forEach(arr::add);
        out.add("models", arr);
        out.addProperty("reachable", ok);
        out.addProperty("provider", provider);
        return out;
    }

    /** Switches between Ollama and Groq, remembering the model chosen for each. */
    static void setProvider(String p) {
        String next = normProvider(p);
        if (next.equals(provider)) return;
        provider = next;
        if (isGroq()) {
            model = groqModel;
        } else {
            try { model = pickModel(); } catch (Exception e) { model = ollamaModel; }
        }
    }

    static void setModel(String m) {
        model = m;
        if (isGroq()) groqModel = m; else ollamaModel = m;
    }

    static void handleApi(HttpExchange x) throws IOException {
        try {
            String host = x.getRequestHeaders().getFirst("Host");
            if (host == null || !(host.equals("localhost:" + webPort) || host.equals("127.0.0.1:" + webPort))) {
                reply(x, 403, "text/plain", "bad host".getBytes()); return;
            }
            if (!TOKEN.equals(x.getRequestHeaders().getFirst("X-Token"))) {
                reply(x, 403, "text/plain", "bad token".getBytes()); return;
            }
            String path = x.getRequestURI().getPath(), method = x.getRequestMethod(), query = x.getRequestURI().getQuery();
            JsonObject body = new JsonObject();
            if (method.equals("POST")) {
                String b = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                if (!b.isBlank()) body = JsonParser.parseString(b).getAsJsonObject();
            }
            JsonObject out = new JsonObject();
            switch (path) {
                case "/api/status": {
                    out.addProperty("model", model == null ? "" : model);
                    out.addProperty("provider", provider);
                    out.addProperty("groqKeySet", !groqKey.isEmpty());
                    out.addProperty("workspace", WORKSPACE.toString());
                    out.addProperty("busy", busy);
                    out.addProperty("autoApprove", autoApprove);
                    json(x, 200, out); return;
                }
                case "/api/models": json(x, 200, listModels()); return;
                case "/api/events": {
                    int since = 0;
                    try { since = Integer.parseInt(queryParam(query, "since")); } catch (NumberFormatException ignored) { }
                    List<JsonObject> snap = new ArrayList<>(events);
                    JsonArray arr = new JsonArray();
                    for (JsonObject event : snap) {
                        if (event.has("id") && event.get("id").getAsInt() > since) arr.add(event);
                    }
                    out.add("events", arr);
                    out.addProperty("busy", busy);
                    json(x, 200, out); return;
                }
                case "/api/files": {
                    JsonArray arr = new JsonArray();
                    String listing = listFiles(".");
                    if (!listing.equals("(empty)")) for (String line : listing.split("\n")) arr.add(line);
                    out.add("files", arr);
                    json(x, 200, out); return;
                }
                case "/api/file": {
                    String p = queryParam(query, "path");
                    out.addProperty("path", p);
                    try {
                        Path f = safePath(p);
                        if (Files.size(f) > 200_000) out.addProperty("content", "(file is larger than 200 KB)");
                        else out.addProperty("content", Files.readString(f, StandardCharsets.UTF_8));
                    } catch (Exception e) {
                        out.addProperty("content", "(cannot show this file as text)");
                    }
                    json(x, 200, out); return;
                }
                case "/api/task": {
                    String text = str(body, "text").trim();
                    if (text.isEmpty()) { reply(x, 400, "text/plain", "empty".getBytes()); return; }
                    if (isGroq() && groqKey.isEmpty()) {
                        reply(x, 400, "text/plain", "Groq needs an API key. Click 'Groq key' at the top, or set GROQ_API_KEY and restart.".getBytes());
                        return;
                    }
                    if (model == null || model.isBlank()) {
                        try { model = pickModel(); } catch (Exception e) { /* reported when the task runs */ }
                    }
                    synchronized (SpringBootAgent.class) {
                        if (busy) { reply(x, 409, "text/plain", "The agent is still working. Press Stop first.".getBytes()); return; }
                        busy = true;
                    }
                    cancel = false;
                    JsonObject u = new JsonObject();
                    u.addProperty("type", "user");
                    u.addProperty("text", text);
                    addEvent(u);
                    Thread t = new Thread(() -> {
                        try {
                            runTask(webMessages, text);
                        } catch (java.net.ConnectException e) {
                            emit("error", isGroq() ? "Cannot reach Groq (" + GROQ_URL + "). Check your internet connection."
                                    : "Cannot reach Ollama at " + BASE_URL + ". Open the Ollama app and try again, or switch to Groq.");
                        } catch (Exception e) {
                            if (cancel) emit("info", "Stopped.");
                            else emit("error", "Error: " + (e.getMessage() == null ? e.toString() : e.getMessage()));
                        } finally {
                            busy = false;
                            JsonObject d = new JsonObject();
                            d.addProperty("type", "done");
                            d.addProperty("text", "");
                            addEvent(d);
                        }
                    });
                    t.setDaemon(true);
                    t.start();
                    out.addProperty("ok", true);
                    json(x, 200, out); return;
                }
                case "/api/approve": {
                    CompletableFuture<Boolean> f = approvals.get(body.has("id") ? body.get("id").getAsInt() : -1);
                    if (f != null) f.complete(body.has("allow") && body.get("allow").getAsBoolean());
                    out.addProperty("ok", f != null);
                    json(x, 200, out); return;
                }
                case "/api/settings": {
                    if (body.has("autoApprove")) autoApprove = body.get("autoApprove").getAsBoolean();
                    if (body.has("groqKey")) groqKey = str(body, "groqKey").trim();
                    if (body.has("provider")) setProvider(str(body, "provider"));
                    if (body.has("model") && !str(body, "model").isBlank()) setModel(str(body, "model"));
                    out.addProperty("ok", true);
                    json(x, 200, out); return;
                }
                case "/api/stop": {
                    cancel = true;
                    approvals.values().forEach(f -> f.complete(false));
                    out.addProperty("ok", true);
                    json(x, 200, out); return;
                }
                case "/api/reset": {
                    if (busy) { reply(x, 409, "text/plain", "busy".getBytes()); return; }
                    events.clear();
                    webMessages = new JsonArray();
                    webMessages.add(message("system", SYSTEM_PROMPT));
                    currentTask = "";
                    out.addProperty("ok", true);
                    json(x, 200, out); return;
                }
                default: reply(x, 404, "text/plain", "not found".getBytes());
            }
        } catch (Exception e) {
            reply(x, 500, "text/plain", String.valueOf(e).getBytes());
        }
    }

    static void webMain() throws Exception {
        webMode = true;
        Files.createDirectories(WORKSPACE);
        try { model = pickModel(); } catch (Exception e) { model = isGroq() ? groqModel : ollamaModel; }
        webMessages.add(message("system", SYSTEM_PROMPT));
        Runtime.getRuntime().addShutdownHook(new Thread(SpringBootAgent::stopServer));

        HttpServer srv = null;
        int start = Integer.parseInt(envOr("AGENT_PORT", "7070"));
        for (int p = start; p < start + 11 && srv == null; p++) {
            try {
                srv = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), p), 0);
                webPort = p;
            } catch (IOException busyPort) { /* try the next port */ }
        }
        if (srv == null) {
            System.out.println("Could not open a web port (tried " + start + "-" + (start + 10) + "). Set AGENT_PORT to a free port.");
            return;
        }
        srv.createContext("/", x -> {
            try {
                String host = x.getRequestHeaders().getFirst("Host");
                boolean okHost = host != null && (host.equals("localhost:" + webPort) || host.equals("127.0.0.1:" + webPort));
                if (okHost && x.getRequestURI().getPath().equals("/favicon.ico")) { reply(x, 204, "image/x-icon", new byte[0]); return; }
                if (!okHost || !x.getRequestURI().getPath().equals("/")) {
                    reply(x, okHost ? 404 : 403, "text/plain", "not found".getBytes()); return;
                }
                reply(x, 200, "text/html; charset=utf-8", UI_HTML.replace("@@TOKEN@@", TOKEN).getBytes(StandardCharsets.UTF_8));
            } catch (Exception e) {
                x.close();
            }
        });
        srv.createContext("/api/", SpringBootAgent::handleApi);
        srv.setExecutor(Executors.newCachedThreadPool(r -> { Thread t = new Thread(r); t.setDaemon(true); return t; }));
        srv.start();

        String url = "http://localhost:" + webPort;
        System.out.println();
        System.out.println("  ==========================================================");
        System.out.println("     SpringBoot Agent   -   by Vetrivel Balakrishnan");
        System.out.println("     Full-stack Spring Boot + React builder (Ollama or Groq)");
        System.out.println("  ==========================================================");
        System.out.println("  Open in your browser:  " + url);
        System.out.println("  AI: " + providerLabel() + " | Model: " + (model == null || model.isEmpty()
                ? (isGroq() ? "(set GROQ_API_KEY)" : "(none - Ollama not reachable yet)") : model) + " | Workspace: " + WORKSPACE);
        if (isGroq() && groqKey.isEmpty()) System.out.println("  Groq key missing: set GROQ_API_KEY, or paste it in the web page ('Groq key').");
        System.out.println("  Press Ctrl+C here to stop. (Use --console for the old command-line mode.)");
        System.out.println();
        try {
            if (java.awt.Desktop.isDesktopSupported() && java.awt.Desktop.getDesktop().isSupported(java.awt.Desktop.Action.BROWSE)) {
                java.awt.Desktop.getDesktop().browse(URI.create(url));
            }
        } catch (Throwable ignored) { /* the user can open the link manually */ }
        Thread.currentThread().join();
    }

    static final String UI_HTML = """
        <!doctype html>
        <html lang="en">
        <head>
        <meta charset="UTF-8">
        <meta name="viewport" content="width=device-width, initial-scale=1">
        <meta name="author" content="Vetrivel Balakrishnan">
        <title>SpringBoot Agent | by Vetrivel Balakrishnan</title>
        <style>
        :root{--side:#0e2b25;--side2:#08191a;--accent:#22c55e;--accent2:#34d399;--ink:#10201c;--muted:#64748b;--bg:#f3f7f5;--card:#fff;--line:#dbe5e0;--danger:#ef4444;--warn:#f59e0b}
        *{box-sizing:border-box}
        html,body{height:100%;margin:0}
        body{font-family:'Segoe UI',system-ui,-apple-system,Roboto,sans-serif;background:var(--bg);color:var(--ink);display:flex;overflow:hidden}
        button{font:inherit;cursor:pointer}
        .side{width:300px;flex:none;display:flex;flex-direction:column;background:linear-gradient(180deg,var(--side),var(--side2));color:#d8efe6}
        .brand{display:flex;gap:12px;align-items:center;padding:22px 20px 16px}
        .logo{width:46px;height:46px;border-radius:14px;display:grid;place-items:center;background:linear-gradient(135deg,var(--accent),var(--accent2));color:#052e1a;box-shadow:0 8px 24px rgba(34,197,94,.35);animation:float 4s ease-in-out infinite}
        .logo svg{width:26px;height:26px}
        .brand h1{margin:0;font-size:1.15rem;color:#fff;letter-spacing:-.01em}
        .brand p{margin:2px 0 0;font-size:.78rem;color:#9fc7b8}
        .files-head{display:flex;justify-content:space-between;align-items:center;padding:12px 20px;border-top:1px solid rgba(255,255,255,.08);font-weight:700;color:#fff}
        .files-head button{background:rgba(255,255,255,.08);border:1px solid rgba(255,255,255,.15);color:#d8efe6;border-radius:10px;padding:5px 12px;font-size:.78rem;transition:.2s}
        .files-head button:hover{background:rgba(255,255,255,.18)}
        .files{flex:1;overflow:auto;padding:0 8px 12px;font-family:Consolas,'Courier New',monospace;font-size:.8rem}
        .file{padding:5px 10px;border-radius:8px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;color:#bfe3d3;transition:background .15s}
        .file.dir{color:#7dd3b0;font-weight:600}
        .file:not(.dir):hover{background:rgba(255,255,255,.1);cursor:pointer;color:#fff}
        .side-foot{padding:14px 20px 18px;border-top:1px solid rgba(255,255,255,.08);font-size:.8rem}
        .side-foot p{margin:10px 0 0;color:#9fc7b8;line-height:1.5}
        .side-foot b{color:#fff}
        .switch-row{display:flex;justify-content:space-between;align-items:center;gap:10px;color:#fff;font-weight:600;cursor:pointer}
        .switch{position:relative;width:46px;height:26px;flex:none}
        .switch input{opacity:0;position:absolute;inset:0;margin:0;cursor:pointer;z-index:2}
        .switch i{position:absolute;inset:0;border-radius:99px;background:#35524a;transition:.25s}
        .switch i:after{content:'';position:absolute;top:3px;left:3px;width:20px;height:20px;border-radius:50%;background:#fff;transition:.25s}
        .switch input:checked+i{background:var(--warn)}
        .switch input:checked+i:after{left:23px}
        .main{flex:1;min-width:0;display:flex;flex-direction:column}
        .top{display:flex;align-items:center;gap:12px;padding:12px 24px;background:rgba(255,255,255,.7);backdrop-filter:blur(10px);border-bottom:1px solid var(--line)}
        .pill{display:flex;align-items:center;gap:8px;padding:6px 14px;border-radius:99px;background:#fff;border:1px solid var(--line);font-size:.85rem;min-width:0;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
        .led{width:9px;height:9px;border-radius:50%;background:var(--accent);box-shadow:0 0 0 0 rgba(34,197,94,.6);animation:pulse 2s infinite}
        .pill.work .led{background:var(--warn);animation:pulse2 1s infinite}
        .pill.off .led{background:var(--danger);animation:none}
        select{max-width:220px;font:inherit;font-size:.85rem;border:1px solid var(--line);border-radius:10px;padding:6px 10px;background:#fff;color:var(--ink)}
        .spacer{flex:1}
        .ghost{background:#fff;border:1px solid var(--line);border-radius:10px;padding:7px 14px;transition:.2s;white-space:nowrap}
        .ghost:hover{border-color:var(--accent);transform:translateY(-1px)}
        .chat{flex:1;overflow:auto;padding:24px 0 8px;scroll-behavior:smooth}
        .welcome{max-width:760px;margin:6vh auto 0;padding:0 24px;text-align:center;animation:pop .5s ease both}
        .welcome h2{font-size:2rem;margin:0 0 8px;letter-spacing:-.02em;background:linear-gradient(90deg,#0f766e,var(--accent),#0ea5e9);-webkit-background-clip:text;background-clip:text;color:transparent}
        .welcome p{color:var(--muted);margin:0 0 22px}
        .chips{display:flex;flex-direction:column;gap:10px;align-items:center}
        .chip{background:#fff;border:1px solid var(--line);border-radius:14px;padding:12px 18px;max-width:640px;text-align:left;transition:.2s;box-shadow:0 2px 8px rgba(16,32,28,.05)}
        .chip:hover{transform:translateY(-3px);border-color:var(--accent);box-shadow:0 10px 24px rgba(34,197,94,.18)}
        .rows{max-width:880px;margin:0 auto;padding:0 24px 0 52px;position:relative}
        .rows:before{content:'';position:absolute;left:29px;top:0;bottom:0;width:2px;background:var(--line)}
        .row{position:relative;margin:14px 0;animation:pop .3s ease both}
        .dot{position:absolute;left:-30px;top:14px;width:14px;height:14px;border-radius:50%;background:#fff;border:2px solid var(--ink)}
        .row.agent .dot,.row.tool .dot,.row.result .dot{background:var(--accent);border-color:var(--accent)}
        .row.approval .dot{background:var(--warn);border-color:var(--warn)}
        .row.error .dot{background:var(--danger);border-color:var(--danger)}
        .row.info .dot,.row.typing .dot{width:10px;height:10px;left:-28px;border-color:var(--muted);background:var(--bg)}
        .bubble{border-radius:16px;padding:14px 18px;line-height:1.55;white-space:pre-wrap;word-wrap:break-word}
        .bubble.user{background:#0f2420;color:#eafff6}
        .bubble.agent{background:#fff;border:1px solid var(--line);box-shadow:0 4px 14px rgba(16,32,28,.05)}
        .bubble p{margin:0 0 8px;white-space:pre-wrap}.bubble p:last-child{margin:0}
        pre.code,pre.result{margin:8px 0 0;background:#0b1512;color:#c7f9e0;border-radius:12px;padding:12px 14px;font:.8rem/1.5 Consolas,'Courier New',monospace;white-space:pre-wrap;word-break:break-word;overflow:auto;max-height:340px}
        pre.result{margin:0;opacity:.95}
        .card{border-radius:14px;padding:12px 16px;background:#fff;border:1px solid var(--line);display:flex;gap:10px;align-items:center;flex-wrap:wrap}
        .card code{font:.85rem Consolas,'Courier New',monospace;word-break:break-all}
        .badge{background:linear-gradient(135deg,var(--accent),var(--accent2));color:#052e1a;font-weight:800;font-size:.7rem;padding:3px 9px;border-radius:99px;letter-spacing:.05em}
        .card.approve{background:#fffbeb;border-color:#fcd34d;flex-direction:column;align-items:flex-start}
        .card.approve.done{opacity:.7}
        .btns{display:flex;gap:10px}
        .btn{border:0;border-radius:10px;padding:8px 18px;font-weight:700;transition:.2s}
        .btn.go{background:var(--accent);color:#04260f}.btn.go:hover{transform:translateY(-2px);box-shadow:0 8px 18px rgba(34,197,94,.4)}
        .btn.no{background:#fee2e2;color:#991b1b}.btn.no:hover{transform:translateY(-2px)}
        .card.error{background:#fef2f2;border-color:#fecaca;color:#991b1b}
        .info{color:var(--muted);font-size:.82rem;padding:4px 0}
        .typing{display:flex;gap:6px;padding:10px 4px}
        .typing span{width:8px;height:8px;border-radius:50%;background:var(--accent);animation:bounce 1.1s infinite}
        .typing span:nth-child(2){animation-delay:.15s}.typing span:nth-child(3){animation-delay:.3s}
        .composer{padding:8px 24px 14px}
        .box{max-width:880px;margin:0 auto;display:flex;align-items:flex-end;gap:10px;background:#fff;border:2px solid var(--line);border-radius:18px;padding:8px 8px 8px 16px;transition:.2s;box-shadow:0 8px 28px rgba(16,32,28,.08)}
        .box:focus-within{border-color:var(--accent);box-shadow:0 8px 28px rgba(34,197,94,.2)}
        textarea{flex:1;border:0;outline:0;resize:none;font:inherit;max-height:160px;padding:8px 0;background:transparent;color:var(--ink)}
        .send{width:44px;height:44px;border:0;border-radius:14px;background:linear-gradient(135deg,var(--accent),var(--accent2));color:#04260f;display:grid;place-items:center;transition:.2s}
        .send:hover{transform:scale(1.07) rotate(-6deg)}.send:disabled{opacity:.5;cursor:not-allowed;transform:none}
        .hint{max-width:880px;margin:8px auto 0;text-align:center;color:var(--muted);font-size:.75rem}
        .modal{position:fixed;inset:0;background:rgba(5,15,12,.6);display:grid;place-items:center;padding:24px;z-index:10;backdrop-filter:blur(4px)}
        .modal[hidden]{display:none}
        .sheet{background:#fff;border-radius:18px;width:min(860px,100%);max-height:85vh;display:flex;flex-direction:column;animation:pop .25s ease both;overflow:hidden}
        .sheet-head{display:flex;justify-content:space-between;align-items:center;padding:14px 18px;border-bottom:1px solid var(--line)}
        .sheet pre{margin:0;padding:16px 18px;overflow:auto;font:.82rem/1.5 Consolas,'Courier New',monospace;background:#0b1512;color:#c7f9e0;flex:1}
        @keyframes pop{from{opacity:0;transform:translateY(10px) scale(.98)}to{opacity:1;transform:none}}
        @keyframes bounce{0%,80%,100%{transform:translateY(0);opacity:.5}40%{transform:translateY(-7px);opacity:1}}
        @keyframes pulse{70%{box-shadow:0 0 0 8px rgba(34,197,94,0)}100%{box-shadow:0 0 0 0 rgba(34,197,94,0)}}
        @keyframes pulse2{0%{box-shadow:0 0 0 0 rgba(245,158,11,.7)}70%{box-shadow:0 0 0 9px rgba(245,158,11,0)}100%{box-shadow:0 0 0 0 rgba(245,158,11,0)}}
        @keyframes float{50%{transform:translateY(-4px) rotate(4deg)}}
        @media(max-width:820px){.side{display:none}.top{padding:10px 14px}.rows{padding-left:40px}}
        @media(prefers-reduced-motion:reduce){*{animation:none!important;transition:none!important}}
        </style>
        </head>
        <body>
        <aside class="side">
          <div class="brand">
            <div class="logo"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M11 20A7 7 0 019.8 6.1C15.5 5 17 4.5 19 2c1 2 2 4.5 2 8 0 5.5-4.8 10-10 10z"/><path d="M2 21c0-3 1.9-5.4 5-6"/></svg></div>
            <div><h1>SpringBoot Agent</h1><p>by Vetrivel Balakrishnan</p></div>
          </div>
          <div class="files-head"><span>Project files</span><button id="refresh">Refresh</button></div>
          <div id="files" class="files"></div>
          <div class="side-foot">
            <label class="switch-row"><span>Run commands without asking</span><span class="switch"><input type="checkbox" id="auto"><i></i></span></label>
            <p>Built by <b>Vetrivel Balakrishnan</b><br><span id="aiinfo">Ollama (local, no key) or Groq (cloud, free key).</span></p>
          </div>
        </aside>
        <main class="main">
          <header class="top">
            <div class="pill" id="pill"><span class="led"></span><span id="pilltext">Starting...</span></div>
            <select id="provider" title="AI provider"><option value="ollama">Ollama (local)</option><option value="groq">Groq (cloud)</option></select>
            <select id="model" title="Model"></select>
            <button class="ghost" id="groqkey" hidden title="Paste your Groq API key (kept in memory only)">Groq key</button>
            <span class="spacer"></span>
            <button class="ghost" id="stop" hidden>Stop</button>
            <button class="ghost" id="newchat">New chat</button>
          </header>
          <section class="chat" id="chat">
            <div class="welcome" id="welcome">
              <h2>What do you want to build?</h2>
              <p>Describe a Spring Boot project. SpringBoot Agent creates it, adds a React UI, builds, runs and tests it.</p>
              <div class="chips">
                <button class="chip" data-t="Create a Spring Boot project called student-api with a Student entity (name, age, email), add a React frontend, build it and run it.">Create student-api with a Student entity, a React UI, then build and run it</button>
                <button class="chip" data-t="Create a Spring Boot project called employee-api with an Employee entity (name, salary, department, email), build it, start the server and test all the APIs.">Create employee-api (name, salary, department) and test all the APIs</button>
                <button class="chip" data-t="Start the employee-api server and test all the APIs.">Start the employee-api server and test all the APIs</button>
              </div>
            </div>
            <div class="rows" id="rows"></div>
          </section>
          <footer class="composer">
            <div class="box">
              <textarea id="input" rows="1" placeholder="Describe what to build, e.g. an Employee API with name, salary and department"></textarea>
              <button class="send" id="send" title="Send"><svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round"><path d="M22 2L11 13"/><path d="M22 2l-7 20-4-9-9-4z"/></svg></button>
            </div>
            <p class="hint">Enter to send &middot; Shift+Enter for a new line</p>
          </footer>
        </main>
        <div class="modal" id="modal" hidden><div class="sheet"><div class="sheet-head"><b id="mtitle"></b><button class="ghost" id="mclose">Close</button></div><pre id="mbody"></pre></div></div>
        <script>
        const TOKEN = '@@TOKEN@@';
        const NL = String.fromCharCode(10);
        const $ = (s) => document.querySelector(s);
        const rows = $('#rows'), chat = $('#chat'), input = $('#input');
        let lastId = 0, busy = false, thinkingRow = null;

        async function api(path, opts) {
          const res = await fetch(path, Object.assign({}, opts, { headers: { 'X-Token': TOKEN, 'Content-Type': 'application/json' } }));
          if (!res.ok) throw new Error((await res.text()) || ('HTTP ' + res.status));
          return res.json();
        }
        function el(tag, cls, text) {
          const e = document.createElement(tag);
          if (cls) e.className = cls;
          if (text !== undefined) e.textContent = text;
          return e;
        }
        function addRow(kind, node) {
          $('#welcome').style.display = 'none';
          const row = el('div', 'row ' + kind);
          row.appendChild(el('span', 'dot'));
          row.appendChild(node);
          rows.appendChild(row);
          chat.scrollTop = chat.scrollHeight;
          return row;
        }
        function clearThinking() { if (thinkingRow) { thinkingRow.remove(); thinkingRow = null; } }
        function richText(text) {
          const box = el('div', 'bubble agent');
          text.split('```').forEach((part, i) => {
            if (i % 2 === 1) {
              const lines = part.split(NL);
              if (lines.length > 1 && lines[0].trim().length < 15) lines.shift();
              box.appendChild(el('pre', 'code', lines.join(NL).trim()));
            } else if (part.trim()) {
              box.appendChild(el('p', '', part.trim()));
            }
          });
          return box;
        }
        async function decide(id, allow) {
          try { await api('/api/approve', { method: 'POST', body: JSON.stringify({ id: id, allow: allow }) }); } catch (e) { /* already handled */ }
        }
        function handle(ev) {
          if (ev.type !== 'thinking') clearThinking();
          switch (ev.type) {
            case 'user': addRow('user', el('div', 'bubble user', ev.text)); break;
            case 'thinking': {
              clearThinking();
              const t = el('div', 'typing');
              t.innerHTML = '<span></span><span></span><span></span>';
              thinkingRow = addRow('typing', t);
              break;
            }
            case 'tool': {
              const c = el('div', 'card');
              c.appendChild(el('span', 'badge', 'RUN'));
              c.appendChild(el('code', '', ev.text));
              addRow('tool', c);
              break;
            }
            case 'result': addRow('result', el('pre', 'result', ev.text)); refreshFiles(); break;
            case 'agent': addRow('agent', richText(ev.text)); break;
            case 'approval': {
              const c = el('div', 'card approve');
              c.id = 'ap' + ev.approvalId;
              c.appendChild(el('div', '', 'The agent wants to ' + ev.text));
              const b = el('div', 'btns');
              const yes = el('button', 'btn go', 'Allow');
              const no = el('button', 'btn no', 'Deny');
              yes.onclick = () => decide(ev.approvalId, true);
              no.onclick = () => decide(ev.approvalId, false);
              b.appendChild(yes); b.appendChild(no);
              c.appendChild(b);
              addRow('approval', c);
              break;
            }
            case 'approval_done': {
              const c = document.getElementById('ap' + ev.approvalId);
              if (c) { c.classList.add('done'); c.querySelector('.btns').textContent = ev.allow ? 'Allowed' : 'Denied'; }
              break;
            }
            case 'error': addRow('error', el('div', 'card error', ev.text)); break;
            case 'done': refreshFiles(); break;
            default: addRow('info', el('div', 'info', ev.text));
          }
        }
        function setBusy(b) {
          busy = b;
          $('#stop').hidden = !b;
          $('#send').disabled = b;
          const pill = $('#pill');
          const model = $('#model').value;
          if (pill.classList.contains('off')) return;
          pill.classList.toggle('work', b);
          $('#pilltext').textContent = b ? 'Working...' : ('Ready' + (model ? ' - ' + model : ''));
        }
        async function poll() {
          try {
            const r = await api('/api/events?since=' + lastId);
            r.events.forEach((ev) => { lastId = ev.id; handle(ev); });
            setBusy(r.busy);
          } catch (e) { /* retry */ }
          setTimeout(poll, 600);
        }
        async function send(text) {
          text = (text || '').trim();
          if (!text || busy) return;
          input.value = '';
          autosize();
          try {
            await api('/api/task', { method: 'POST', body: JSON.stringify({ text: text }) });
            setBusy(true);
          } catch (e) {
            addRow('error', el('div', 'card error', String(e.message)));
          }
        }
        function autosize() {
          input.style.height = 'auto';
          input.style.height = Math.min(input.scrollHeight, 160) + 'px';
        }
        async function refreshFiles() {
          try {
            const r = await api('/api/files');
            const box = $('#files');
            box.textContent = '';
            r.files.forEach((p) => {
              const isDir = p.endsWith('/');
              const parts = p.split('/').filter(Boolean);
              const row = el('div', 'file' + (isDir ? ' dir' : ''), parts[parts.length - 1] + (isDir ? '/' : ''));
              row.style.paddingLeft = (10 + (parts.length - 1) * 14) + 'px';
              row.title = p;
              if (!isDir) row.onclick = () => openFile(p);
              box.appendChild(row);
            });
          } catch (e) { /* ignore */ }
        }
        async function openFile(p) {
          try {
            const r = await api('/api/file?path=' + encodeURIComponent(p));
            $('#mtitle').textContent = p;
            $('#mbody').textContent = r.content;
            $('#modal').hidden = false;
          } catch (e) { /* ignore */ }
        }
        async function loadStatus() {
          const s = await api('/api/status');
          $('#auto').checked = s.autoApprove;
          const groq = s.provider === 'groq';
          $('#provider').value = s.provider;
          $('#groqkey').hidden = !groq;
          $('#groqkey').textContent = s.groqKeySet ? 'Groq key \u2713' : 'Set Groq key';
          $('#aiinfo').textContent = groq ? 'Using Groq (cloud). Your prompts and code are sent to Groq.' : 'Using Ollama (local, no API key).';
          const m = await api('/api/models');
          const sel = $('#model');
          sel.textContent = '';
          m.models.forEach((n) => { const o = el('option', '', n); o.value = n; sel.appendChild(o); });
          if (s.model && m.models.indexOf(s.model) < 0) { const o = el('option', '', s.model); o.value = s.model; sel.appendChild(o); }
          if (s.model) sel.value = s.model;
          const pill = $('#pill');
          if (!m.reachable) {
            pill.classList.add('off');
            $('#pilltext').textContent = !groq ? 'Ollama not reachable - open the Ollama app'
              : (s.groqKeySet ? 'Groq not reachable - check the key / internet' : 'Groq needs an API key - click Set Groq key');
          } else {
            pill.classList.remove('off');
            setBusy(s.busy);
          }
        }
        $('#send').onclick = () => send(input.value);
        input.addEventListener('input', autosize);
        input.addEventListener('keydown', (e) => { if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); send(input.value); } });
        document.querySelectorAll('.chip').forEach((c) => { c.onclick = () => { input.value = c.getAttribute('data-t'); autosize(); input.focus(); }; });
        $('#refresh').onclick = refreshFiles;
        $('#auto').onchange = (e) => api('/api/settings', { method: 'POST', body: JSON.stringify({ autoApprove: e.target.checked }) });
        $('#model').onchange = async (e) => { await api('/api/settings', { method: 'POST', body: JSON.stringify({ model: e.target.value }) }); loadStatus(); };
        $('#provider').onchange = async (e) => {
          await api('/api/settings', { method: 'POST', body: JSON.stringify({ provider: e.target.value }) });
          const s = await api('/api/status');
          if (s.provider === 'groq' && !s.groqKeySet) await askGroqKey();
          loadStatus();
        };
        async function askGroqKey() {
          const k = window.prompt('Paste your Groq API key (free at console.groq.com/keys).' + NL
            + 'It is kept in memory only. To keep it, set GROQ_API_KEY before starting the agent.');
          if (k === null) return;
          await api('/api/settings', { method: 'POST', body: JSON.stringify({ groqKey: k.trim() }) });
        }
        $('#groqkey').onclick = async () => { await askGroqKey(); loadStatus(); };
        $('#stop').onclick = () => api('/api/stop', { method: 'POST', body: '{}' });
        $('#newchat').onclick = async () => {
          try {
            await api('/api/reset', { method: 'POST', body: '{}' });
            rows.textContent = ''; lastId = 0; thinkingRow = null;
            $('#welcome').style.display = '';
          } catch (e) { addRow('error', el('div', 'card error', 'Wait for the agent to finish, or press Stop first.')); }
        };
        $('#mclose').onclick = () => { $('#modal').hidden = true; };
        $('#modal').onclick = (e) => { if (e.target.id === 'modal') $('#modal').hidden = true; };
        loadStatus(); refreshFiles(); poll();
        setInterval(loadStatus, 15000);
        </script>
        </body>
        </html>
        """;

    static JsonObject message(String role, String content) {
        JsonObject m = new JsonObject();
        m.addProperty("role", role);
        m.addProperty("content", content);
        return m;
    }

    static String abbreviate(String s) {
        return s.length() > 140 ? s.substring(0, 140) + "..." : s;
    }

    static final Set<String> CONFIRMATIONS = Set.of("y", "yes", "ok", "okay", "run", "go", "continue", "sure", "proceed", "start", "next");

    static void runTask(JsonArray messages, String task) throws Exception {
        // short replies like "yes" / "run" mean "continue", not a new task
        if (CONFIRMATIONS.contains(task.toLowerCase().replaceAll("[^a-z ]", "").trim())) {
            task = "Continue. Do the next step now by calling a tool. Do not explain or write instructions. "
                 + "Use the exact project names from your instructions.";
        } else {
            currentTask = task;
        }
        // always tell the model which projects really exist (small models otherwise invent names)
        messages.get(0).getAsJsonObject().addProperty("content", SYSTEM_PROMPT + projectsInfo());
        int nudges = 0;
        messages.add(message("user", task));
        Map<String, Integer> seen = new HashMap<>();   // loop guard: how often each exact call was made
        for (int step = 0; step < MAX_STEPS; step++) {
            if (cancel) { emit("info", "Stopped."); return; }
            emit("thinking", "");
            JsonObject msg = callModel(messages);
            messages.add(msg);

            JsonArray calls = msg.has("tool_calls") && msg.get("tool_calls").isJsonArray()
                    ? msg.getAsJsonArray("tool_calls") : new JsonArray();
            if (calls.size() == 0) {
                String text = msg.get("content").getAsString();
                text = text.replaceAll("(?s)<think>.*?</think>", "").replace("</think>", "").replace("<think>", "").trim();
                boolean describing = text.isEmpty() || text.contains("```") || text.matches(
                        "(?s).*\\b(start_server|test_all_apis|generate_crud|create_spring_boot_project|start_frontend|run_command)\\b.*");
                if (seen.isEmpty() && describing && nudges < 2) {
                    nudges++;
                    emit("info", "[model described steps instead of acting - asking it to call a tool]");
                    messages.add(message("user", "You described steps instead of doing them. Call a tool directly now, "
                            + "using the exact project name from your instructions. Do not write instructions for me."));
                    continue;
                }
                emit("agent", text);
                return;
            }
            for (JsonElement el : calls) {
                String callId = str(el.getAsJsonObject(), "id");
                JsonObject fn = el.getAsJsonObject().getAsJsonObject("function");
                String name = str(fn, "name");
                JsonObject args = new JsonObject();
                if (fn.has("arguments") && !fn.get("arguments").isJsonNull()) {
                    JsonElement a = fn.get("arguments");
                    try {
                        args = a.isJsonObject() ? a.getAsJsonObject() : JsonParser.parseString(a.getAsString()).getAsJsonObject();
                    } catch (Exception badJson) { /* leave args empty; the tool reports what is missing */ }
                }
                if (args.has("project")) {   // show (and count) the real project name, not a placeholder like PROJECT
                    String real = resolveProject(str(args, "project"));
                    if (real != null) args.addProperty("project", real);
                }
                emit("tool", name + " " + abbreviate(args.toString()));
                int times = seen.merge(name + args, 1, Integer::sum);
                if (times >= 5) {
                    JsonObject stop = message("tool", "Stopped: the same call was repeated too many times.");
                    stop.addProperty("tool_name", name);
                    stop.addProperty("tool_call_id", callId);
                    messages.add(stop);
                    emit("agent", "Stopped: the model kept repeating the same step (" + name + "). "
                            + "Small models do this. Use a bigger one (qwen3:4b or larger, or switch to Groq) or rephrase the task.");
                    return;
                }
                String result = times >= 3
                        ? "You already made this exact call " + (times - 1) + " times. Do NOT repeat it. "
                          + "Read the earlier results, then try a different approach or give your final answer."
                        : callTool(name, args);
                emit("result", result);
                JsonObject toolMsg = message("tool", result);
                toolMsg.addProperty("tool_name", name);
                toolMsg.addProperty("tool_call_id", callId);
                messages.add(toolMsg);
            }
        }
        emit("agent", "Stopped after " + MAX_STEPS + " steps. Tell me to continue if needed.");
    }

    public static void main(String[] args) throws Exception {
        boolean console = Arrays.asList(args).contains("--console") || "console".equalsIgnoreCase(envOr("AGENT_UI", "web"));
        if (console) consoleMain();
        else webMain();
    }

    static void consoleMain() throws Exception {
        try {
            model = pickModel();
        } catch (java.net.ConnectException e) {
            System.out.println("Cannot reach Ollama at " + BASE_URL + ". Open the Ollama app and try again (or set AI_PROVIDER=groq).");
            return;
        } catch (Exception e) {
            System.out.println("Problem talking to " + providerLabel() + ": " + e.getMessage());
            return;
        }
        Files.createDirectories(WORKSPACE);
        Runtime.getRuntime().addShutdownHook(new Thread(SpringBootAgent::stopServer));
        System.out.println();
        System.out.println("  ==========================================================");
        System.out.println("     SpringBoot Agent   -   by Vetrivel Balakrishnan");
        System.out.println("     Full-stack Spring Boot + React builder (Ollama or Groq)");
        System.out.println("  ==========================================================");
        System.out.println("  AI: " + providerLabel() + " | Model: " + model + " | Workspace: " + WORKSPACE);
        System.out.println();
        System.out.println("Example: Create a Spring Boot project called student-api with a Student entity (name, age, email), add a React frontend, build and run it.");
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
    // so the rest of the code works unchanged. Run with:  java SpringBootAgent.java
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
                    if (c < 0x20 || c == 0x2028 || c == 0x2029) sb.append(String.format("\\u%04x", (int) c));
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
