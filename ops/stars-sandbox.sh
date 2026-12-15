#!/usr/bin/env bash
# Only a separate bot created on Telegram's Test Server. Never source production .env.
set -euo pipefail
set +x
cd "$(dirname "$0")/.."
if [[ -z ${JAVA_HOME:-} && -x "$HOME/.jdks/temurin-21.0.10/bin/java" ]]; then
    export JAVA_HOME="$HOME/.jdks/temurin-21.0.10"
fi
if command -v mvn >/dev/null; then
    maven=mvn
else
    candidates=("$HOME"/.m2/wrapper/dists/apache-maven-3.9.*/*/apache-maven-*/bin/mvn)
    maven=${candidates[-1]}
    [[ -x "$maven" ]] || { echo 'Нужен Maven 3.9 и JDK 21.' >&2; exit 1; }
fi
read -rp 'Ваш ID в Test Server (Enter для режима /id без покупок) > ' owner
owner=${owner:-0}
[[ $owner =~ ^(0|[1-9][0-9]{0,15})$ ]] || { echo 'Нужен числовой ID.' >&2; exit 1; }
read -rsp 'Токен от тестового @BotFather > ' token
echo
[[ $token =~ ^[0-9]+:[A-Za-z0-9_-]+$ ]] || { echo 'Неверный формат токена.' >&2; exit 1; }
export TEC_STARS_SANDBOX=1 TEC_STARS_SANDBOX_OWNER="$owner" TEC_STARS_SANDBOX_TOKEN="$token"
exec "$maven" -Dtest=StarsSandbox -Djacoco.skip=true test
