# =====================================================================================
# Dockerfile multi-stage do MCP Server de Documentação do JDK 25
#
# Por que 3 estágios?
#   1. builder         -> compila o JAR com Maven + JDK 25 (ferramentas pesadas).
#   2. docs-extractor  -> descompacta o ZIP oficial do Javadoc.
#   3. runtime         -> imagem final, contendo apenas JRE 25 + JAR + Javadoc extraído.
# Nem o Maven, nem o código-fonte, nem o ZIP original chegam à imagem final, o que
# reduz o tamanho e a superfície de ataque.
#
# Cache de camadas: os estágios 1 e 2 são independentes. Se você alterar apenas o
# código Java, o Docker reaproveita a camada com o Javadoc já extraído (milhares de
# arquivos HTML), e vice-versa.
# =====================================================================================

# -------------------------------------------------------------------------------------
# Estágio 1: build da aplicação Java 25
# -------------------------------------------------------------------------------------
FROM maven:3.9-eclipse-temurin-25 AS builder
WORKDIR /build
# Copia primeiro só o pom.xml e baixa as dependências: essa camada fica em cache
# enquanto o pom.xml não mudar, acelerando rebuilds após mudanças no código.
COPY pom.xml .
RUN mvn dependency:go-offline -B
# Agora copia o código-fonte e gera o JAR executável (testes já rodam localmente/CI).
COPY src ./src
RUN mvn clean package -DskipTests -B

# -------------------------------------------------------------------------------------
# Estágio 2: extração do Javadoc oficial do JDK 25
# -------------------------------------------------------------------------------------
FROM alpine:3.20 AS docs-extractor
WORKDIR /docs
# O curinga aceita qualquer versão de patch (ex.: jdk-25.0.5.0.2_doc-all.zip).
COPY docs/jdk-25*_doc-all.zip ./
# O ZIP contém a pasta "docs/api", portanto o resultado fica em /extracted/docs/api.
RUN unzip -q jdk-25*_doc-all.zip -d /extracted && rm jdk-25*_doc-all.zip

# -------------------------------------------------------------------------------------
# Estágio 3: imagem final de runtime (somente JRE 25, base Alpine)
# -------------------------------------------------------------------------------------
FROM eclipse-temurin:25-jre-alpine
WORKDIR /app

# JAR gerado pelo spring-boot-maven-plugin (contém todas as dependências).
COPY --from=builder /build/target/jdk25-mcp-server-*.jar app.jar
# Javadoc extraído -> /app/javadoc/docs/api (valor de jdk.docs.path).
COPY --from=docs-extractor /extracted /app/javadoc

# Porta HTTP/SSE do MCP Server.
EXPOSE 8080

# -XX:+UseContainerSupport : a JVM respeita os limites de CPU/memória do contêiner.
# -XX:MaxRAMPercentage=75.0: o heap pode usar até 75% da memória do contêiner.
ENTRYPOINT ["java", "-XX:+UseContainerSupport", "-XX:MaxRAMPercentage=75.0", "-jar", "app.jar"]
