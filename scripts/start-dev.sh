#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

PROFILE="${SPRING_PROFILES_ACTIVE:-dev}"
if [[ "${1:-}" == "mysql" ]]; then
  docker compose --env-file .env -f infra/docker-compose.yml up -d mysql
  echo "MySQL started. Use SPRING_PROFILES_ACTIVE=dev with DEV_DATABASE_* variables, or configure the selected profile."
  exit 0
fi
if [[ "$PROFILE" == "dev" && -z "${EXPORT_APPROVAL_RULES_VERSION+x}" ]]; then
  export EXPORT_APPROVAL_RULES_VERSION=local-dev-require-review-v1
fi

command -v curl >/dev/null || { echo "错误：需要 curl 才能等待后端健康检查。" >&2; exit 1; }
command -v npm >/dev/null || { echo "错误：未找到 npm，请安装 Node.js 22+。" >&2; exit 1; }
if [[ -x ./mvnw ]]; then MVN=./mvnw
elif command -v mvn >/dev/null; then MVN=mvn
else echo "错误：未找到 Maven 3.9+ 或 mvnw。" >&2; exit 1
fi

BACKEND_LOG="${TMPDIR:-/tmp}/gmweb-backend.log"
FRONTEND_LOG="${TMPDIR:-/tmp}/gmweb-frontend.log"
echo "启动 GM Web（profile=${PROFILE}）..."
"${MVN}" spring-boot:run -Dspring-boot.run.profiles="${PROFILE}" >"${BACKEND_LOG}" 2>&1 &
BACKEND_PID=$!
npm run dev >"${FRONTEND_LOG}" 2>&1 &
FRONTEND_PID=$!
cleanup() { kill "${BACKEND_PID}" "${FRONTEND_PID}" 2>/dev/null || true; }
trap cleanup EXIT INT TERM

for _ in {1..60}; do
  if curl -fsS http://127.0.0.1:8080/actuator/health >/dev/null 2>&1; then
    echo "后端已就绪：http://localhost:8080"
    echo "前端：http://localhost:5173"
    echo "Swagger：http://localhost:8080/swagger-ui/index.html"
    echo "日志：${BACKEND_LOG}、${FRONTEND_LOG}"
    wait
    exit $?
  fi
  if ! kill -0 "${BACKEND_PID}" 2>/dev/null; then
    echo "后端启动失败，请查看 ${BACKEND_LOG}" >&2
    exit 1
  fi
  sleep 1
done
echo "后端健康检查超时，请查看 ${BACKEND_LOG}" >&2
exit 1
