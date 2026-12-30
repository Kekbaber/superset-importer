#!/usr/bin/env bash
# Обновление контейнера Superset Importer на хосте (НЕ внутри контейнера).
#
# Использование:
#   scripts/update-docker.sh [--check] [--version X.Y.Z] [--no-backup]
#
#   --check          только показать текущую и последнюю версию, ничего не менять
#   --version VER    обновить/проверить конкретную версию (без запроса к GitHub)
#   --no-backup      не создавать архив ./data перед обновлением
#   -h, --help       справка
#
# Переменные окружения:
#   GITHUB_TOKEN     опциональный токен для GitHub API (больше лимит запросов)
#   IMPORTER_UPDATE_TIMEOUT  ожидание healthy/HTTP в секундах (по умолч. 180)
#   IMPORTER_HEALTH_URL      URL проверки (по умолч. http://127.0.0.1:8090/login.html)

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
ENV_FILE="${PROJECT_DIR}/.env"
DATA_DIR="${PROJECT_DIR}/data"
BACKUP_DIR="${PROJECT_DIR}/backups"
IMAGE_REPO="ghcr.io/kekbaber/superset-importer"
GITHUB_REPO="Kekbaber/superset-importer"
HEALTH_URL="${IMPORTER_HEALTH_URL:-http://127.0.0.1:8090/login.html}"
WAIT_TIMEOUT="${IMPORTER_UPDATE_TIMEOUT:-180}"

CHECK_ONLY=0
NO_BACKUP=0
TARGET_VERSION=""
ENV_BACKUP=""

usage() {
  awk 'NR > 1 && /^#/ { sub(/^# ?/, ""); print; next } NR > 1 { exit }' "${BASH_SOURCE[0]}"
}

cleanup() {
  if [ -n "${ENV_BACKUP}" ] && [ -f "${ENV_BACKUP}" ]; then
    rm -f "${ENV_BACKUP}"
  fi
}
trap cleanup EXIT

while [ $# -gt 0 ]; do
  case "$1" in
    --check)
      CHECK_ONLY=1
      shift
      ;;
    --no-backup)
      NO_BACKUP=1
      shift
      ;;
    --version)
      if [ $# -lt 2 ]; then
        echo "ERROR: --version требует значение" >&2
        exit 2
      fi
      TARGET_VERSION="$2"
      shift 2
      ;;
    --version=*)
      TARGET_VERSION="${1#--version=}"
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "ERROR: неизвестный аргумент: $1" >&2
      usage >&2
      exit 2
      ;;
  esac
done

if ! [[ "${WAIT_TIMEOUT}" =~ ^[0-9]+$ ]] || [ "${WAIT_TIMEOUT}" -le 0 ]; then
  echo "ERROR: IMPORTER_UPDATE_TIMEOUT должен быть положительным целым числом" >&2
  exit 2
fi

normalize_version() {
  local v="$1"
  v="${v#v}"
  v="${v#V}"
  printf '%s' "$v"
}

validate_version() {
  local v="$1"
  [[ "${v}" =~ ^[A-Za-z0-9][A-Za-z0-9._-]*$ ]]
}

if ! command -v docker >/dev/null 2>&1; then
  echo "ERROR: docker не найден в PATH. Скрипт запускается на хосте с установленным Docker." >&2
  exit 1
fi

if docker compose version >/dev/null 2>&1; then
  COMPOSE=(docker compose)
elif command -v docker-compose >/dev/null 2>&1; then
  COMPOSE=(docker-compose)
else
  echo "ERROR: не найден docker compose (плагин или docker-compose)" >&2
  exit 1
fi

cd "${PROJECT_DIR}"

read_env_version() {
  local file="$1" value="" line
  if [ ! -f "${file}" ]; then
    return 0
  fi
  while IFS= read -r line || [ -n "${line}" ]; do
    line="${line%$'\r'}"
    if [[ "${line}" =~ ^[[:space:]]*IMPORTER_VERSION[[:space:]]*=[[:space:]]*(.*)$ ]]; then
      value="${BASH_REMATCH[1]}"
      # обрезаем хвостовые пробелы
      value="${value%"${value##*[![:space:]]}"}"
      # снимаем кавычки, если они есть
      if [[ "${value}" == \"*\" && "${value}" == *\" ]]; then
        value="${value#\"}"
        value="${value%\"}"
      elif [[ "${value}" == \'*\' && "${value}" == *\' ]]; then
        value="${value#\'}"
        value="${value%\'}"
      fi
    fi
  done < "${file}"
  printf '%s' "${value}"
}

write_env_version() {
  local file="$1" value="$2" tmp
  tmp="$(mktemp "${file}.tmp.XXXXXX")"
  if [ -f "${file}" ]; then
    awk -v ver="${value}" '
      BEGIN { done = 0 }
      /^[[:space:]]*IMPORTER_VERSION[[:space:]]*=/ {
        if (!done) {
          print "IMPORTER_VERSION=" ver
          done = 1
        }
        next
      }
      { print }
      END {
        if (!done) print "IMPORTER_VERSION=" ver
      }
    ' "${file}" > "${tmp}"
    chmod --reference="${file}" "${tmp}" 2>/dev/null || true
  else
    printf 'IMPORTER_VERSION=%s\n' "${value}" > "${tmp}"
  fi
  mv "${tmp}" "${file}"
}

resolve_container_id() {
  local cid=""
  cid="$("${COMPOSE[@]}" ps -q superset-importer 2>/dev/null | head -n1 || true)"
  if [ -z "${cid}" ]; then
    cid="$(docker ps -q --filter "name=^/superset-importer$" 2>/dev/null | head -n1 || true)"
  fi
  printf '%s' "${cid}"
}

detect_current_version() {
  local cid="$1" label="" env_ver=""
  if [ -n "${cid}" ]; then
    label="$(docker inspect --format '{{ index .Config.Labels "org.opencontainers.image.version" }}' "${cid}" 2>/dev/null || true)"
    case "${label}" in
      "<no value>"|"<nil>"|"null"|"") label="" ;;
    esac
  fi
  if [ -n "${label}" ]; then
    printf '%s' "${label}"
    return 0
  fi
  env_ver="$(read_env_version "${ENV_FILE}")"
  if [ -n "${env_ver}" ]; then
    printf '%s' "${env_ver}"
    return 0
  fi
  printf '%s' "latest"
}

fetch_latest_version() {
  local url="https://api.github.com/repos/${GITHUB_REPO}/releases/latest"
  local response version
  local curl_args=(-fsSL --max-time 20 -H "Accept: application/vnd.github+json" -H "User-Agent: superset-importer-update-script")
  if [ -n "${GITHUB_TOKEN:-}" ]; then
    curl_args+=(-H "Authorization: Bearer ${GITHUB_TOKEN}")
  fi
  if ! command -v curl >/dev/null 2>&1; then
    echo "ERROR: curl не найден, укажите версию через --version" >&2
    return 1
  fi
  if ! response="$(curl "${curl_args[@]}" "${url}")"; then
    echo "ERROR: не удалось получить последний релиз с GitHub (${url})" >&2
    return 1
  fi
  version="$(printf '%s' "${response}" | tr -d '\r' | sed -n 's/.*"tag_name"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' | head -n1)"
  if [ -z "${version}" ]; then
    echo "ERROR: в ответе GitHub не найден tag_name релиза" >&2
    return 1
  fi
  normalize_version "${version}"
}

http_check() {
  if command -v curl >/dev/null 2>&1; then
    curl -fsS --max-time 3 "${HEALTH_URL}" >/dev/null 2>&1
  elif command -v wget >/dev/null 2>&1; then
    wget -q -T 3 -O /dev/null "${HEALTH_URL}" >/dev/null 2>&1
  else
    # нет HTTP-клиента — полагаемся на Docker healthcheck
    return 0
  fi
}

wait_healthy() {
  local elapsed=0 cid state health http_ok
  while [ "${elapsed}" -lt "${WAIT_TIMEOUT}" ]; do
    cid="$(resolve_container_id)"
    if [ -n "${cid}" ]; then
      state="$(docker inspect --format '{{.State.Status}}' "${cid}" 2>/dev/null || true)"
      health="$(docker inspect --format '{{if .State.Health}}{{.State.Health.Status}}{{end}}' "${cid}" 2>/dev/null || true)"
      if [ "${state}" = "exited" ] || [ "${state}" = "dead" ]; then
        echo "ERROR: контейнер завершился (state=${state})" >&2
        return 1
      fi
      http_ok=0
      if http_check; then
        http_ok=1
      fi
      if [ -n "${health}" ]; then
        case "${health}" in
          healthy)
            if [ "${http_ok}" -eq 1 ]; then
              return 0
            fi
            ;;
          unhealthy)
            echo "ERROR: контейнер unhealthy" >&2
            return 1
            ;;
        esac
      elif [ "${state}" = "running" ] && [ "${http_ok}" -eq 1 ]; then
        # Образ без HEALTHCHECK — считаем успехом ответ HTTP.
        return 0
      fi
    fi
    sleep 2
    elapsed=$((elapsed + 2))
  done
  echo "ERROR: контейнер не стал healthy/отзывчивым за ${WAIT_TIMEOUT} с" >&2
  return 1
}

# --- целевая версия ---
if [ -n "${TARGET_VERSION}" ]; then
  TARGET_VERSION="$(normalize_version "${TARGET_VERSION}")"
else
  TARGET_VERSION="$(fetch_latest_version)"
fi

if ! validate_version "${TARGET_VERSION}"; then
  echo "ERROR: недопустимая версия: ${TARGET_VERSION}" >&2
  exit 2
fi

CONTAINER_ID="$(resolve_container_id)"
CURRENT_VERSION="$(detect_current_version "${CONTAINER_ID}")"

echo "Текущая версия: ${CURRENT_VERSION}"
echo "Целевая версия: ${TARGET_VERSION}"

if [ "${CHECK_ONLY}" -eq 1 ]; then
  if [ "${CURRENT_VERSION}" = "${TARGET_VERSION}" ]; then
    echo "Обновление не требуется."
  else
    echo "Доступно обновление: ${CURRENT_VERSION} -> ${TARGET_VERSION}"
  fi
  exit 0
fi

if [ "${CURRENT_VERSION}" = "${TARGET_VERSION}" ]; then
  echo "Уже установлена версия ${TARGET_VERSION} — обновление не требуется."
  exit 0
fi

# --- backup ./data ---
if [ "${NO_BACKUP}" -eq 0 ]; then
  if [ -d "${DATA_DIR}" ]; then
    if ! command -v tar >/dev/null 2>&1; then
      echo "ERROR: tar не найден. Установите tar или запустите с --no-backup." >&2
      exit 1
    fi
    mkdir -p "${BACKUP_DIR}"
    BACKUP_ARCHIVE="${BACKUP_DIR}/data-backup-$(date +%Y%m%d-%H%M%S).tar.gz"
    echo "Создание backup: ${BACKUP_ARCHIVE}"
    tar -czf "${BACKUP_ARCHIVE}" -C "${PROJECT_DIR}" data
  else
    echo "Каталог ./data не найден — backup не требуется."
  fi
else
  echo "Backup пропущен (--no-backup)."
fi

# --- сохраняем предыдущее состояние для отката ---
HAD_ENV=0
if [ -f "${ENV_FILE}" ]; then
  HAD_ENV=1
  ENV_BACKUP="$(mktemp)"
  cp "${ENV_FILE}" "${ENV_BACKUP}"
fi
PREV_ENV_VERSION="$(read_env_version "${ENV_FILE}")"
PREV_IMAGE_ID=""
if [ -n "${CONTAINER_ID}" ]; then
  PREV_IMAGE_ID="$(docker inspect --format '{{.Image}}' "${CONTAINER_ID}" 2>/dev/null || true)"
fi

rollback() {
  echo "Обновление не удалось — выполняется откат на предыдущую версию..." >&2

  if [ "${HAD_ENV}" -eq 1 ]; then
    cp "${ENV_BACKUP}" "${ENV_FILE}"
  else
    rm -f "${ENV_FILE}"
  fi

  if [ -n "${PREV_IMAGE_ID}" ]; then
    # Возвращаем тег, который был в compose до обновления (обычно предыдущая
    # версия из .env, либо latest), на старый образ по его ID.
    local restore_tag="${PREV_ENV_VERSION:-latest}"
    restore_tag="$(normalize_version "${restore_tag}")"
    if [ -n "${restore_tag}" ]; then
      docker tag "${PREV_IMAGE_ID}" "${IMAGE_REPO}:${restore_tag}" >/dev/null 2>&1 || true
    fi
    if "${COMPOSE[@]}" up -d --force-recreate; then
      if wait_healthy; then
        echo "Откат выполнен: контейнер снова работает (${CURRENT_VERSION})." >&2
      else
        echo "Контейнер перезапущен после отката, но не прошёл проверку готовности." >&2
      fi
    else
      echo "ERROR: не удалось перезапустить контейнер после отката." >&2
    fi
  else
    echo "Предыдущий образ контейнера не найден — автоматический откат невозможен." >&2
  fi
}

# --- обновляем .env и образ ---
echo "Обновление ${CURRENT_VERSION} -> ${TARGET_VERSION}..."
write_env_version "${ENV_FILE}" "${TARGET_VERSION}"

if ! "${COMPOSE[@]}" pull superset-importer; then
  echo "ERROR: docker compose pull завершился с ошибкой" >&2
  rollback
  exit 1
fi

if ! "${COMPOSE[@]}" up -d; then
  echo "ERROR: docker compose up -d завершился с ошибкой" >&2
  rollback
  exit 1
fi

if ! wait_healthy; then
  rollback
  exit 1
fi

echo "Обновление завершено: контейнер работает на версии ${TARGET_VERSION}."
