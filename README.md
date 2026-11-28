# SpringBoot Agent

A free AI coding agent that builds Spring Boot projects for you, with a web interface.

Built by **Vetrivel Balakrishnan**.

Describe the API you want in plain English. The agent creates the project, writes the code, builds it with Maven, runs it and tests it.

You can choose the AI that drives it:

| Provider | Where it runs | Key | Speed |
|---|---|---|---|
| [Ollama](https://ollama.com) | on your computer, nothing leaves it | none | depends on your PC |
| [Groq](https://console.groq.com) | in the cloud | free API key | very fast |

You can switch between them at any time from the dropdown at the top of the web page.

## What it can do

- Create a real Spring Boot project from [start.spring.io](https://start.spring.io) (Maven, Java 17)
- Generate the Entity, Repository, Service and REST Controller for any entity (full CRUD)
- Generate an animated React frontend (Vite + Framer Motion) for the API
- List, read, write and edit files inside its workspace folder
- Run shell commands such as Maven builds, **after you approve each one**
- Start and stop the generated Spring Boot app in the background, and test every endpoint
- Show every step live in the browser, with a file explorer and a file viewer

## Requirements

- JDK 17 or newer (`java -version`)
- **One** of these:
  - Ollama running locally, with a model that supports tools, for example `ollama pull qwen3:4b`
  - A free Groq API key from <https://console.groq.com/keys>
- Internet access (for start.spring.io, Maven and npm downloads)
- Optional: Node.js LTS for the React frontend

No extra libraries. JSON support is built in, so the **Gson jar is no longer needed**.

## Project layout

```
SpringBootAgent.java   the agent, its web server and its web page (all in one file)
run.bat                Windows launcher
workspace/             projects created by the agent (created on first run)
SpringAgent.java       older command-line version (optional)
OllamaAgent.java       first simple version (optional)
```

## Run it

**Easiest:** open `run.bat` in Notepad, put your Groq key after `MY_GROQ_KEY=` (or leave it empty to use Ollama), save it, then double-click it.

Windows PowerShell with Groq:
```
$env:GROQ_API_KEY="gsk_your_key_here"
java SpringBootAgent.java
```

Windows PowerShell with Ollama:
```
$env:OLLAMA_MODEL="qwen3:4b"
java SpringBootAgent.java
```

Windows Command Prompt:
```
set GROQ_API_KEY=gsk_your_key_here
java SpringBootAgent.java
```

Then open <http://localhost:7070>. Try:

> Create a Spring Boot project called student-api with a Student entity (name, age, email), build it, run it and test it.

You can also paste the Groq key in the page: choose **Groq (cloud)** at the top and click **Set Groq key**. A key you paste is kept only until the agent stops.

Stop the agent with `Ctrl+C`. Closing the browser tab does not stop it. Add `--console` to use the command-line mode instead of the web page.

## Settings (environment variables)

| Variable | Default | Purpose |
|---|---|---|
| `AI_PROVIDER` | `groq` if `GROQ_API_KEY` is set, else `ollama` | Which AI to use at start-up |
| `GROQ_API_KEY` | (none) | Your Groq key |
| `GROQ_MODEL` | `openai/gpt-oss-120b` | Groq model (others: `openai/gpt-oss-20b`, `llama-3.3-70b-versatile`, `llama-3.1-8b-instant`) |
| `GROQ_URL` | `https://api.groq.com/openai/v1` | Groq address |
| `GROQ_MAX_CHARS` | `40000` | Largest history sent to Groq (older tool output is shortened) |
| `OLLAMA_MODEL` | `qwen3:4b` if installed | Ollama model |
| `OLLAMA_URL` | `http://localhost:11434` | Ollama address |
| `OLLAMA_CTX` | `16384` | Ollama context size in tokens |
| `OLLAMA_THINK` | `false` | Let the model reason longer (slower) |
| `AGENT_PORT` | `7070` | Port of the web interface |
| `AGENT_WORKSPACE` | `workspace` | Folder the agent may read and write |
| `AGENT_CMD_TIMEOUT` | `600` | Seconds allowed per command |
| `AGENT_JAVA_VERSION` | `17` | Java version for new projects |
| `AGENT_AUTO_APPROVE` | `false` | Skip the Allow/Deny prompt (not recommended) |

## Groq free tier

The free tier has per-minute and per-day limits on requests and tokens. The exact numbers are on your [Groq limits page](https://console.groq.com/settings/limits). One full "create, build, run and test" task can use tens of thousands of tokens.

- If you hit a **per-minute** limit, the agent waits and retries on its own.
- If you hit a **daily** limit, it stops and tells you. Pick another Groq model or switch to Ollama.

## Safety

- File tools only work inside the workspace folder.
- **Shell commands are not limited to the workspace.** Once you click Allow, a command runs with your normal user permissions. Read every approval before allowing it.
- Keep "Run commands without asking" switched off.
- With Groq, your prompts, file contents and command output are sent to Groq's servers. Use Ollama for private code.
- Never commit your Groq key to Git. Keep it in an environment variable, not in source files you share. If you put it in `run.bat`, don't upload that file.
- The server only listens on `127.0.0.1` and is meant for one user on one computer. Do not expose it to the internet.
- Use Git on any project you let the agent edit, so changes can be undone.
- AI models can make mistakes or invent answers after a failed tool call. If a step shows an error, do not trust the text that follows.

## Troubleshooting

- **"package com.google.gson does not exist"**: you are running an old copy. Use this `SpringBootAgent.java`; it needs no jar.
- **"Address already in use"**: another copy is still running. Stop it, or set `AGENT_PORT` to another number.
- **Groq rejected the API key (401)**: the key is wrong or was deleted. Create a new one at <https://console.groq.com/keys>.
- **Groq rate limit reached**: wait, choose a smaller model, or switch to Ollama.
- **Ollama not reachable**: open the Ollama app, or switch to Groq.
- **Ollama error about tools**: choose a model that supports tool calling.
- **A step fails for a project**: check that `AGENT_WORKSPACE` is the folder that contains the project, not the project itself.

## License

Add a license of your choice (for example MIT) in a `LICENSE` file.
