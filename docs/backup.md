# Cópia do banco

Três comandos em `scripts/backup/`: `backup` copia e cifra, `restore` restaura
num banco vazio, `rotate` aplica a retenção. Nada aqui tem agenda nem conhece a
produção: ligar isto ao banco de verdade é um passo do dono.

O plano gratuito do Supabase não entrega backup para baixar, e a
[documentação](https://supabase.com/docs/guides/platform/backups) recomenda
exportar com regularidade e guardar fora de lá. O plano em uso se confere no
painel.

## O que precisa

- Linux ou WSL, com bash e utilitários GNU.
- `psql`, `pg_dump` e `pg_restore` da **mesma versão principal** do servidor
  (`SHOW server_version`). Os scripts conferem e recusam se for outra.
- [`age`](https://github.com/FiloSottile/age) 1.4.0.

## Chaves

```bash
age-keygen -o economize-backup.key   # faça fora de qualquer repositório
age-keygen -y economize-backup.key   # mostra a chave pública, age1...
```

| Chave | Onde fica | Para quê |
| --- | --- | --- |
| Pública (`age1...`) | na máquina que faz o backup | só cifra; não abre nada |
| Privada (`AGE-SECRET-KEY-...`) | gerenciador de senhas e uma segunda cópia offline | abre todas as cópias |

A chave privada não fica na máquina que faz o backup nem junto das cópias: quem
levasse as duas teria o banco. **Sem ela as cópias são irrecuperáveis**, e não
há porta dos fundos. Ao trocar de chave, guarde a antiga enquanto existir cópia
feita com ela.

## Segredos que ficam de fora

O dump traz algumas colunas já cifradas pela aplicação, e a chave delas não
está no banco. Guarde estes valores no gerenciador de senhas, **separados das
cópias**:

| Segredo | Sem ele, depois de restaurar |
| --- | --- |
| `SECRET_ENCRYPTION_KEY`, com `SECRET_ENCRYPTION_KEY_ID` e `SECRET_ENCRYPTION_PREVIOUS_KEYS` | a chave de IA de cada usuário fica ilegível e precisa ser recadastrada |
| `JWT_SECRET` | o segundo fator fica ilegível; cada um entra com código de recuperação e recadastra |

O resto dos dados volta sem eles. Anote o valor junto da data: uma cópia antiga
precisa do segredo que valia no dia dela.

## Copiar

```bash
export PGHOST=... PGPORT=5432 PGUSER=... PGDATABASE=postgres
read -rs PGPASSWORD && export PGPASSWORD   # não fica no histórico
export BACKUP_RECIPIENT=age1...
export BACKUP_DIR=/caminho/privado
export BACKUP_LABEL=producao               # opcional; o padrão é o nome do banco
scripts/backup/backup
```

- No Supabase, use a conexão direta ou o pooler em modo **sessão** (porta 5432),
  e não o modo transação (6543).
- Fora de `localhost` a conexão exige TLS. Para conferir também o certificado,
  baixe o do painel e use `PGSSLMODE=verify-full` com `PGSSLROOTCERT`.
- O dump vai direto para o `age`: nada em claro toca o disco. Se algo falha no
  meio, nenhum arquivo fica com nome de cópia.
- O arquivo se chama `economize-db-RÓTULO-AAAAMMDDTHHMMSSZ.dump.age`. O rótulo
  só aceita `a-z`, `0-9` e hífen; no nome do banco, maiúscula vira minúscula e
  outro caractere vira hífen. Todo projeto do Supabase usa o banco `postgres`:
  com mais de um na mesma pasta, dê um `BACKUP_LABEL` a cada um.
- A saída traz o SHA-256: compare depois de enviar para outro lugar.

Entram o esquema `public` inteiro (com `flyway_schema_history`) e a extensão
`uuid-ossp`. **Não entram** os esquemas da plataforma (`auth`, `storage`...),
arquivos do Storage, papéis, permissões e configuração do projeto. Migration que
use outra extensão tem de incluí-la em `scripts/backup/backup`.

## Onde guardar

`BACKUP_DIR` tem de ser privado e estar em outro provedor ou máquina que não o
do banco; um disco externo ou um bucket privado servem. **Nunca neste
repositório**, nem em artefato ou release dele: ele é público, e uma cópia
publicada continua com quem a baixou. O `backup` só aceita a
pasta quando o git diz que ela não está num repositório; com qualquer outra
resposta, recusa e mostra o que o git disse.

## Retenção

```bash
scripts/backup/rotate                          # lista o que removeria
scripts/backup/rotate --apply                  # remove
scripts/backup/rotate --daily 14 --weekly 8    # outra retenção
```

O padrão guarda a cópia mais nova de cada um dos últimos 7 dias com cópia e de
cada uma das últimas 4 semanas com cópia, **para cada rótulo**. Só toca em
arquivo comum com o nome que o `backup` dá, direto em `BACKUP_DIR`.

Cópias com o nome antigo, sem rótulo (`economize-db-AAAAMMDDTHHMMSSZ.dump.age`),
continuam restaurando e contam como um grupo à parte. Como esse grupo não recebe
cópia nova, as últimas dele ficam até serem removidas à mão.

## Restaurar

```bash
export PGHOST=... PGPORT=5432 PGUSER=... PGDATABASE=...   # o banco NOVO
read -rs PGPASSWORD && export PGPASSWORD
export BACKUP_IDENTITY_FILE=/caminho/economize-backup.key
scripts/backup/restore /caminho/economize-db-producao-20260101T030000Z.dump.age
```

- O destino tem de estar vazio. Com tabela, visão ou sequência em qualquer
  esquema ele recusa; a exceção são `auth`, `storage`, `realtime` e `vault`, que
  um projeto novo do Supabase já traz.
- O arquivo é conferido inteiro antes de tocar no banco, e tudo entra numa
  transação só: ou volta completo, ou o destino continua vazio.
- Regras de RLS criadas à mão no painel citam papéis do Supabase; num Postgres
  comum, crie esses papéis antes, ou a restauração falha e é desfeita.

Depois, aponte uma instância da API para o banco novo **antes** de trocar a
produção: ao subir, o Flyway confere o checksum das migrations e o Hibernate
confere o mapeamento.

## Ensaio

`.github/workflows/restore-drill.yml` roda a volta inteira com dado inventado e
chave criada na hora, sempre que os scripts ou as migrations mudam. Ele prova
que os scripts funcionam, e não que a **sua** cópia abre: de tempos em tempos,
restaure uma cópia real num banco local descartável.

Para rodar aqui, com um Postgres descartável em `PG*` e um banco já migrado:

```bash
scripts/backup/tests/rotate-test
DRILL_SOURCE_DB=economize_drill scripts/backup/tests/drill
```

O ensaio **grava dado inventado** nesse banco e cria e remove outros ao lado:
nunca o aponte para um banco de verdade.
