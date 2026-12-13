@echo off
rem Plugin launcher for Windows, bin\jolt-nrepl-mcp's twin. Runs an installed
rem release binary when one is on PATH; otherwise runs this checkout with
rem jolt. JOLT_NREPL_MCP_SOURCE=1 forces the checkout, for working on it.
setlocal
if not defined JOLT_NREPL_MCP_CWD set "JOLT_NREPL_MCP_CWD=%CD%"
if defined JOLT_NREPL_MCP_SOURCE goto source
set "release="
for %%I in (jolt-nrepl-mcp.exe) do set "release=%%~$PATH:I"
if not defined release goto source
"%release%" %*
exit /b
:source
rem cd rather than JOLT_PWD: the nREPL servers nrepl_start launches inherit
rem this environment, and must resolve their own project, not this one.
cd /d "%~dp0.." || exit /b 1
if not defined JOLT set "JOLT=jolt"
"%JOLT%" -m jolt-nrepl-mcp.server %*
