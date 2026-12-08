# Corporate Meeting Room & Facility Booking Platform

Java 17+ only, no external libraries.

## Web interface
Windows: double-click `run-web.bat` (or run it in Command Prompt), then open http://localhost:8080
Any OS:  `./run-web.sh`

Use the "Acting as" menu (top right) to switch user: employees book, managers approve their team's requests,
the facility team (Ravi Kumar, Sneha Rao) approves special rooms and manages maintenance.

## Tests and console demo
`build.sh` (Linux/Mac/Git Bash) compiles, runs the 29 tests and the console demo, writing `demo-output/`.

## Layout
src/main/java/com/acme/facility/{model,store,engine,service,app,web}, src/test, web/index.html
