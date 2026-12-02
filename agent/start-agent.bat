@echo off
chcp 65001 > nul
title Jannus III - Agente
cd /d "%~dp0"
java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8 -jar jannus-agent.jar
pause
