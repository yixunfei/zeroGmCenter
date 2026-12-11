@echo off
setlocal
cd /d "%~dp0.."
set "PROFILE=%~1"
if /I "%PROFILE%"=="mysql" (
  docker compose --env-file .env -f infra\docker-compose.yml up -d mysql
  echo MySQL started. Use SPRING_PROFILES_ACTIVE=dev with DEV_DATABASE_* variables, or configure the selected profile.
  exit /b 0
)
if "%PROFILE%"=="" set "PROFILE=%SPRING_PROFILES_ACTIVE%"
if "%PROFILE%"=="" set "PROFILE=dev"
if /I "%PROFILE%"=="dev" if not defined EXPORT_APPROVAL_RULES_VERSION set "EXPORT_APPROVAL_RULES_VERSION=local-dev-require-review-v1"
where npm >nul 2>&1 || (echo Error: Node.js 22+ and npm are required.& exit /b 1)
where curl >nul 2>&1 || (echo Error: curl is required for the health check.& exit /b 1)
if exist mvnw.cmd (set "MVN=mvnw.cmd") else (where mvn >nul 2>&1 || (echo Error: Maven 3.9+ or mvnw is required.& exit /b 1))
if "%MVN%"=="" set "MVN=mvn"
start "backend" cmd /c "call %MVN% spring-boot:run -Dspring-boot.run.profiles=%PROFILE% > %%TEMP%%\gmweb-backend.log 2>&1"
start "frontend" cmd /c "npm run dev > %%TEMP%%\gmweb-frontend.log 2>&1"
for /L %%i in (1,1,60) do (
  curl -fsS http://127.0.0.1:8080/actuator/health >nul 2>&1 && goto ready
  timeout /t 1 /nobreak >nul
)
echo Backend health check timed out. See %%TEMP%%\gmweb-backend.log.
exit /b 1
:ready
echo Backend: http://localhost:8080
echo Frontend: http://localhost:5173
echo Swagger: http://localhost:8080/swagger-ui/index.html
echo Logs: %%TEMP%%\gmweb-backend.log and %%TEMP%%\gmweb-frontend.log
