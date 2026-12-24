# As duas bases vão presas ao digest, para o mesmo commit partir sempre delas.
# A tag ao lado é para leitura, e o Dependabot atualiza as duas partes
FROM maven:3.9.6-eclipse-temurin-17@sha256:29a1658b1f3078e07c2b17f7b519b45eb47f65d9628e887eac45a8c5c8f939d4 AS build
WORKDIR /app
# As dependências vêm numa camada só delas: enquanto o pom não mudar, o deploy
# reaproveita o cache em vez de baixar o repositório inteiro a cada push
COPY pom.xml .
# o "|| true" existe porque go-offline falha em alguns plugins sem quebrar nada:
# o que faltar é baixado no package abaixo, então isto é otimização, não requisito
RUN mvn -B dependency:go-offline || true
COPY src ./src
# Os testes rodam na CI; aqui eles só somariam minutos ao deploy
RUN mvn -B clean package -DskipTests

FROM eclipse-temurin:17-jre-alpine@sha256:2b4113ae80e31f103b284dd3bc3e008add670cf8555417b5b289fa1128f2f0a3
# Usuário próprio da aplicação: sem senha, sem shell de login e sem home
RUN addgroup -S -g 10001 app \
 && adduser -S -D -H -h /nonexistent -s /sbin/nologin -u 10001 -G app app
WORKDIR /app
# O jar é do root, e a aplicação só o lê. O que ela grava (upload grande,
# exportação de dados, bibliotecas nativas) vai para o java.io.tmpdir, que é o
# /tmp e já aceita qualquer usuário; o log sai no stdout
COPY --from=build --chown=root:app --chmod=440 /app/target/*.jar app.jar

# Mesmos valores do render.yaml (que sobrescreve esta linha em producao) e pelo
# mesmo motivo: o teto tem de caber no CONTAINER, contando metaspace, buffers
# diretos e pilhas de thread — nao so no heap. Ver o comentario longo la.
# Medido em producao em 16/09/2026: o metaspace vivia a 118 MB de um teto de
# 128 e a JVM saiu com status 3 (ExitOnOutOfMemoryError). Tirou-se do heap,
# que sobrava, para dar ao metaspace, que nao tinha folga. Racional completo
# no render.yaml, junto das medidas.
ENV JAVA_OPTS="-Xmx192m -XX:MaxMetaspaceSize=176m -XX:MaxDirectMemorySize=32m -XX:ReservedCodeCacheSize=40m -Xss512k -XX:+UseSerialGC -XX:+ExitOnOutOfMemoryError"

EXPOSE 8080

# Por número, para a plataforma saber que não é root sem abrir o /etc/passwd
USER 10001:10001

# O sh só existe para expandir o JAVA_OPTS; o exec põe o java no lugar dele,
# como PID 1, e é o java que recebe o sinal de parada
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar app.jar"]
