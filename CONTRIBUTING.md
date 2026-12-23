# Como o trabalho anda neste repositório

Três branches, e **produção sai de `develop`**: o que é juntado ali vai ao ar.

```
develop  ──►  homolog  ──►  main
   │            │             │
   │            │             └─ ninguém publica daqui; é a cópia de segurança
   │            └─ ambiente aposentado; o branch é só passagem para a main
   └─ economize-api                                      (o que o dono usa)
```

Quem diz isso ao Render é o `render.yaml` (`branch: develop`, `autoDeploy: true`).

## Checks obrigatórios

Os três branches exigem os mesmos quatro, verdes no commit que entra:

- `Build & Test`: a suíte;
- `Migrations contra Postgres`: as migrations num banco de verdade;
- `Segredos no histórico`: a varredura de segredo;
- `CodeQL (Java)`: padrão inseguro no código.

A regra **vale para o administrador também**. Proteção que o dono contorna num
clique é combinado, não portão; quem quiser passar por cima precisa desligá-la
antes, de propósito e à vista. Force-push e apagar o branch também são recusados.

## develop

Onde o trabalho acontece e **de onde produção é publicada**. O trabalho entra
por pull request: push direto de commit que ainda não passou pelos checks é
recusado. O Render publica em `economize-api` a cada merge, e é por isso que o
portão está no GitHub e não no Render: o Render publica o que chega, então o
filtro precisa estar em quem deixa chegar.

Depois de cada merge, o workflow `Conferir produção` espera o commit novo
aparecer no ar e faz uma conferência só de leitura. Se algo falha, ele abre uma
issue com o passo que falhou.

Para desfazer uma publicação: Rollback no painel do Render, e depois a correção
por pull request.

## homolog

Recebe merge de `develop`. O ambiente `economize-api-homolog` foi aposentado, e
hoje nada é publicado daqui; a definição dele está guardada em
`render.homolog.yaml`, para o caso de voltar.

Sem ele, o único ensaio de uma migration antes de produção é o check
`Migrations contra Postgres`.

## main

Recebe merge de `homolog`, por pull request. Não publica nada: fica como cópia
de segurança do que já rodou em produção.

## Migration

Arquivo de migration aplicado é **imutável** — o Flyway guarda o checksum do
arquivo inteiro. Corrigir é sempre com migration nova.

A esteira monta o schema do zero a cada push (`V1` até a última) e sobe a
aplicação com `ddl-auto=validate` contra ele. Os dois erros que derrubam um
deploy — SQL inválido e coluna que não bate com o mapeamento — morrem aí.

## Como o merge entra

**Merge commit**, e não rebase nem squash. A primeira versão da proteção exigia
histórico linear, e isso obriga o merge a reescrever os commits — o que faz `homolog`
divergir de `main` no instante seguinte ao merge. Como `homolog` também é protegido (sem
force-push, com razão), ele fica impossível de realinhar sem afrouxar a regra.

Com merge commit, `homolog` continua ancestral de `main`, tudo avança por fast-forward, e a
proteção que importa fica de pé: check verde obrigatório, sem push direto, sem force-push,
sem apagar branch.

## Commit

Conventional Commits em inglês, imperativo, minúsculas, sem ponto final.
Assunto curto (~35 caracteres, teto de 50), **só o assunto**: sem corpo e sem
rodapé. Um commit por parte lógica, com o teste no mesmo commit do código.
