# shellcheck shell=bash
# Partes comuns de backup, restore e rotate. Não é para executar direto.

avisar() { printf '%s\n' "$*" >&2; }
morrer() { avisar "erro: $*"; exit 1; }
uso_errado() { avisar "erro: $*"; exit 2; }

exigir_programas() {
  local p
  for p in "$@"; do
    command -v "$p" > /dev/null || morrer "falta o programa '$p'"
  done
}

# A conexão vem só do ambiente, nas variáveis que o próprio Postgres lê.
# Em argumento ela apareceria na lista de processos e no histórico do terminal.
exigir_conexao() {
  local v
  for v in PGHOST PGUSER PGDATABASE; do
    [ -n "${!v:-}" ] || uso_errado "defina $v no ambiente"
  done
  # O padrão do Postgres ("prefer") aceita conversar sem TLS sem avisar
  case "$PGHOST" in
    localhost | 127.* | ::1 | /*) ;;
    *) export PGSSLMODE="${PGSSLMODE:-require}" ;;
  esac
}

# As mensagens do Postgres citam servidor, usuário e banco. O valor mais longo
# sai primeiro: um usuário que contém o nome do banco some inteiro.
esconder_conexao() {
  local linha v valores
  mapfile -t valores < <(printf '%s\n' "${PGPASSWORD:-}" "$PGHOST" "$PGDATABASE" "$PGUSER" |
    awk '{ print length, $0 }' | sort -rn | cut -d' ' -f2-)
  while IFS= read -r linha || [ -n "$linha" ]; do
    for v in "${valores[@]}"; do
      [ -z "$v" ] || linha=${linha//"$v"/***}
    done
    printf '%s\n' "$linha"
  done >&2
}

consultar() { psql -XAtqw -v ON_ERROR_STOP=1 -c "$1" 2> /dev/null; }

# pg_dump mais velho que o servidor não copia; mais novo gera arquivo que o
# servidor de volta pode não entender. Por isso a mesma versão principal.
exigir_mesma_versao() { # programa
  local servidor cliente
  servidor=$(consultar 'show server_version_num') ||
    morrer "não conectou no banco; confira as variáveis PG* (os detalhes não são impressos)"
  servidor=$((servidor / 10000))
  cliente=$("$1" --version | sed -E 's/^[^)]*\) ([0-9]+).*/\1/')
  [ "$cliente" = "$servidor" ] ||
    morrer "$1 é da versão $cliente e o servidor é da $servidor; use a mesma versão principal"
}

exigir_pasta() {
  [ -n "${BACKUP_DIR:-}" ] || uso_errado "defina BACKUP_DIR no ambiente"
  # Não cria: pasta ausente costuma ser disco externo que não montou
  [ -d "$BACKUP_DIR" ] || uso_errado "a pasta de BACKUP_DIR não existe"
  BACKUP_DIR=$(cd "$BACKUP_DIR" && pwd -P)
}
