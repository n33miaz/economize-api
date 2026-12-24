<div align="center">

<picture>
  <source media="(prefers-color-scheme: dark)" srcset=".github/assets/banner-dark.svg">
  <img width="100%" alt="Economize! API: o backend das suas finanças" src=".github/assets/banner-light.svg">
</picture>

[![CI](https://github.com/n33miaz/economize-api/actions/workflows/ci.yml/badge.svg?branch=develop)](https://github.com/n33miaz/economize-api/actions/workflows/ci.yml?query=branch%3Adevelop)
![Java 17](https://img.shields.io/badge/Java-17-8A6410)
![Spring Boot 3.5](https://img.shields.io/badge/Spring%20Boot-3.5-8A6410)

[App](https://github.com/n33miaz/economize-app) · [Contrato da API](docs/openapi.json) · [Como rodar](#como-rodar) · [Como contribuir](CONTRIBUTING.md)

</div>

**Esta é a API do Economize!, um aplicativo de finanças pessoais para quem quer importar o extrato do banco e entender para
onde foi o dinheiro.** Ela guarda os dados, aplica as regras e calcula todos os totais: o app só mostra os números, e por
isso duas telas nunca discordam entre si.

**Estado:** em uso e em desenvolvimento ativo. O que é juntado na `develop` vai para produção.

<div align="center">

<picture>
  <source media="(prefers-color-scheme: dark)" srcset=".github/assets/demo-dark.svg">
  <img width="800" alt="Um pedido do resumo de novembro de 2026 e a resposta em JSON, ao lado de barras com aluguel, fatura e mercado" src=".github/assets/demo-light.svg">
</picture>

<sub>Resposta resumida, com valores fictícios.</sub>

</div>

## O que ela faz

| Área | O que faz |
|---|---|
| **Extrato** | Importa CSV, OFX, PDF, XLSX e TXT, com um leitor por layout de banco |
| **Open Finance** | Lê contas pela Pluggy; opcional e desligado por padrão |
| **Categorias** | Sugere por regras, põe a dúvida numa fila de revisão e aprende com a correção |
| **Faxina** | Tira das somas o que não foi gasto: transferência entre contas próprias, aplicação, duplicata e estorno. Pode ser desfeita |
| **Análise** | Mês ou ciclo de fatura, teto por categoria, totais por dia e projeção de parcelas |
| **Cartões e recorrências** | Faturas, reserva para a fatura, assinaturas e previsão de saldo |
| **Casa** | Duas pessoas leem juntas sem misturar os extratos |
| **Assistente** | Responde com os mesmos números que as telas mostram |
| **Mercado** | Cotações, índices e notícias, com cache e provedor reserva |

## Arquitetura

```mermaid
flowchart LR
    app["App e site<br/>Expo"] -->|HTTPS e JWT| api["Economize! API<br/>Spring Boot, WebFlux"]
    api --> db[("PostgreSQL<br/>Flyway")]
    api -.->|opcional| of["Open Finance<br/>Pluggy"]
    api -.->|opcional| ai["Provedor de IA"]
    api -.->|opcional| mq["RabbitMQ"]
    api --> mk["Cotações e notícias"]
```

- **WebFlux com JPA bloqueante:** cada acesso ao banco roda em `Mono.fromCallable`, no `boundedElastic`.
- **Migration aplicada é imutável:** corrigir é sempre com migration nova. O CI monta o schema do zero e sobe a aplicação
  com `ddl-auto=validate`.
- **O dono é filtro da consulta:** pedir o recurso de outra pessoa não confirma que ele existe.
- **Log sem e-mail:** as linhas identificam o usuário pelo id.
- **Erro em `ProblemDetail`,** com mensagem que diz o que fazer.

**Stack:** Java 17, Spring Boot 3.5, WebFlux, Spring Data JPA, PostgreSQL, Flyway, Spring Security com JWT e TOTP,
Resilience4j, Bucket4j, Caffeine, Spring AI, Apache POI, PDFBox e Commons CSV.

## Como rodar

Você precisa do JDK 17 e do Docker. O Maven vem no repositório (`mvnw`).

```bash
git clone https://github.com/n33miaz/economize-api.git
cd economize-api
cp .env.example .env    # edite DB_PASSWORD e JWT_SECRET no .env antes de seguir
docker compose up -d postgres
./mvnw spring-boot:run
```

Antes do último comando, edite o `.env`: com o banco do `docker-compose.yml`, use `DB_PASSWORD=economize`, e gere um valor
aleatório para `JWT_SECRET`. A API sobe em `http://localhost:8080`, com o Swagger em `/swagger-ui.html`.

> [!NOTE]
> Para trocar um valor sem editar o `.env`, passe-o como argumento de linha de comando: ele vence o arquivo.

Com Docker, depois de preencher o `.env`:

```bash
docker build -t economize-api .
docker run -p 8080:8080 --env-file .env economize-api
```

Dentro do container, `localhost` é o próprio container: aponte `DB_URL` para um endereço que ele alcance.

A aplicação roda com usuário próprio (uid 10001) e só grava em `/tmp`. O `docker stop` encerra o processo Java
diretamente, e `JAVA_OPTS` troca as opções da JVM.

## Configuração

O [`.env.example`](.env.example) explica cada chave. As principais:

| Variável | Obrigatória | Para que serve |
|---|---|---|
| `DB_URL`, `DB_USER`, `DB_PASSWORD` | Sim | Conexão com o PostgreSQL |
| `JWT_SECRET` | Sim | Assinatura dos tokens; mínimo de 32 caracteres |
| `BRAPI_TOKEN` | Sim | Cotações de ações e índices pela brapi.dev; com o valor de exemplo a API sobe, sem essas cotações |
| `GEMINI_API_KEY` | Não | Chave do servidor para o assistente |
| `CORS_ALLOWED_ORIGINS` | Não | Origens liberadas; o padrão cobre o Expo local |
| `SECRET_ENCRYPTION_KEY` | Não | Permite que cada usuário cadastre a própria chave de IA, guardada cifrada |
| `PLUGGY_ENABLED` e `PLUGGY_*` | Não | Open Finance |
| `RABBITMQ_*` | Não | Só com o profile `rabbit` |
| `SPRINGDOC_ENABLED` | Não | Swagger e OpenAPI; opcional e fora do `.env.example`; ligado por padrão e desligado em produção |

## Testes

```bash
./mvnw verify                                           # suíte e cobertura mínima
./mvnw -Ppostgres-it -Djacoco.skip=true test            # integração em PostgreSQL; precisa do Docker
```

O build exige cobertura mínima. Nenhum extrato real é versionado: os casos de teste são escritos à mão a partir do layout
de cada banco.

O contrato fica em [`docs/openapi.json`](docs/openapi.json), e o CI reprova quando ele fica para trás do código.

## Contribuir e segurança

O fluxo de branches e os checks obrigatórios estão em [CONTRIBUTING.md](CONTRIBUTING.md). Para relatar uma
vulnerabilidade, siga a [política de segurança](SECURITY.md). Não abra issue pública.

---

Desenvolvido por [Neemias Cormino Manso](https://www.linkedin.com/in/neemiasmanso/). O repositório ainda não tem um arquivo
de licença.
