@echo off
setlocal
set "APP_HOME=%~dp0"
start "" "%APP_HOME%runtime\bin\javaw.exe" -Dpalco.home="%APP_HOME%." -Dfile.encoding=UTF-8 -Xms128m -Xmx768m -XX:+UseG1GC -XX:MaxGCPauseMillis=40 -XX:ReservedCodeCacheSize=128m -cp "%APP_HOME%app\*;%APP_HOME%app\lib\*" br.com.palco.Launcher
endlocal
