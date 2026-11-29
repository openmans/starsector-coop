@echo off
set JAVA_HOME=C:\Users\Artur\hermes-tools\android-build\jdk21.0.12_12
set PATH=%JAVA_HOME%\bin;%PATH%
cd /d C:\Users\Artur\AppData\Local\hermes\cache\scratch\starsector-coop
call gradlew.bat test --console=plain
echo EXITCODE=%ERRORLEVEL%
