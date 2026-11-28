@echo off
REM SpringBoot Agent launcher - by Vetrivel Balakrishnan
REM No gson jar needed. Requires JDK 17+.

REM ---- Groq (cloud, fast): paste your free key from https://console.groq.com/keys after the = sign.
REM      Leave it empty to use Ollama (or a GROQ_API_KEY you already set in Windows).
REM      Do not share this file once it holds your key.
set MY_GROQ_KEY=
if not "%MY_GROQ_KEY%"=="" set GROQ_API_KEY=%MY_GROQ_KEY%

REM ---- Ollama (local, no key): model to use when Groq is not chosen
if "%OLLAMA_MODEL%"=="" set OLLAMA_MODEL=qwen3:4b

cd /d "%~dp0"
java SpringBootAgent.java
pause
