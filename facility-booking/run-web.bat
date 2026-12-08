@echo off
REM Builds the project and starts the web interface at http://localhost:8080
cd /d "%~dp0"
if exist out rmdir /s /q out
mkdir out\main
dir /s /b src\main\*.java > main.txt
javac -d out\main @main.txt
if errorlevel 1 (echo Build failed. Make sure a JDK 17+ is installed: javac -version & pause & exit /b 1)
start "" http://localhost:8080
java -cp out\main com.acme.facility.web.WebServer 8080
pause
