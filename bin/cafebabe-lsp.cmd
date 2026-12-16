@echo off
rem Starts the cafebabe language server on stdin/stdout. Java 21 or newer: %CAFEBABE_JAVA_HOME%, else %JAVA_HOME%, else java on the PATH.
setlocal
set "jar=%~dp0..\dist\server.jar"
if not exist "%jar%" (
  echo cafebabe: %jar% is missing; build it with: cd jvm ^&^& mvnw -q -Dmaven.test.skip=true package 1>&2
  exit /b 1
)
set "java=java"
if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "java=%JAVA_HOME%\bin\java.exe"
if defined CAFEBABE_JAVA_HOME if exist "%CAFEBABE_JAVA_HOME%\bin\java.exe" set "java=%CAFEBABE_JAVA_HOME%\bin\java.exe"
if not defined CAFEBABE_JVM_OPTS set "CAFEBABE_JVM_OPTS=-Xmx2g"
set "log="
if "%~1"=="--log" (set "log=-Dcafebabe.log=%~2" & shift & shift)
"%java%" %CAFEBABE_JVM_OPTS% -Xss8m -XX:+UseSerialGC -XX:+UseStringDeduplication %log% -jar "%jar%"
