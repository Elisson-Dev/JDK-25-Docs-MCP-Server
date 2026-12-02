# Guia de Implementação — MCP Server de Documentação do JDK 25

Este documento explica, passo a passo, **o que foi construído, por que e como cada parte funciona**. Ele complementa os comentários Javadoc presentes em cada arquivo do código-fonte.

---

## Sumário

1. [Visão geral](#1-visão-geral)
2. [Estrutura de diretórios](#2-estrutura-de-diretórios)
3. [Passo 1 — Configuração do projeto Maven](#passo-1--configuração-do-projeto-maven-pomxml)
4. [Passo 2 — Ponto de entrada da aplicação](#passo-2--ponto-de-entrada-applicationjava)
5. [Passo 3 — Modelo do índice](#passo-3--modelo-do-índice-javadocindexentryjava)
6. [Passo 4 — Parser HTML → Markdown](#passo-4--parser-html--markdown-javadocparserjava)
7. [Passo 5 — Serviço de indexação e busca](#passo-5--serviço-de-indexação-e-busca-javadocservicejava)
8. [Passo 6 — Ferramentas MCP](#passo-6--ferramentas-mcp-jdkdocsmcptoolsjava)
9. [Passo 7 — Registro das ferramentas no MCP Server](#passo-7--registro-das-ferramentas-mcpserverconfigjava)
10. [Passo 8 — Configuração (application.properties)](#passo-8--configuração-applicationproperties)
11. [Passo 9 — Testes automatizados](#passo-9--testes-automatizados)
12. [Passo 10 — Contêiner Docker](#passo-10--contêiner-docker-dockerfile)
13. [Passo 11 — Integração com o Continue](#passo-11--integração-com-o-continue-vs-code)
14. [Correções aplicadas durante a implementação](#correções-aplicadas-durante-a-implementação)
15. [Recursos do Java moderno utilizados](#recursos-do-java-moderno-utilizados)
16. [Solução de problemas](#solução-de-problemas)

---

## 1. Visão geral

O objetivo é permitir que o assistente **Continue** (VS Code) consulte a documentação **oficial e offline** do JDK 25, evitando que a LLM "alucine" APIs recentes como `ScopedValue`, `StableValue` ou `Gatherers`.

Para isso foi criado um servidor **MCP (Model Context Protocol)** que:

- roda em um contêiner Docker com o Javadoc do JDK 25 embutido;
- indexa ~5.000 tipos do JDK em memória na inicialização;
- expõe 3 *tools* via **HTTP + SSE** (Server-Sent Events) usando JSON-RPC 2.0;
- devolve a documentação em **Markdown limpo**, economizando tokens.

### Arquitetura em camadas

```mermaid
flowchart TD
    C["Continue (VS Code)"] -->|"GET /sse e POST /mcp/message"| T["Transporte HTTP/SSE<br/>Spring AI MCP Server WebMVC"]
    T -->|"JSON-RPC tools/call"| M["JdkDocsMcpTools<br/>camada de protocolo"]
    M --> S["JavadocService<br/>índice + cache"]
    S --> P["JavadocParser<br/>Jsoup HTML para Markdown"]
    P --> D[("Javadoc JDK 25<br/>/app/javadoc/docs/api")]
```

### Fluxo de uma consulta

```mermaid
sequenceDiagram
    participant Dev as Desenvolvedor
    participant Cont as Continue
    participant LLM
    participant MCP as MCP Server
    participant Idx as Índice em memória

    Dev->>Cont: "Como usar ScopedValue?"
    Cont->>LLM: prompt + lista de tools
    LLM->>Cont: chamar search_jdk25_classes("ScopedValue")
    Cont->>MCP: POST /mcp/message (tools/call)
    MCP->>Idx: busca no ConcurrentHashMap
    Idx-->>MCP: java.lang.ScopedValue
    MCP-->>Cont: lista Markdown
    LLM->>Cont: chamar get_jdk25_class_details("java.lang.ScopedValue")
    Cont->>MCP: POST /mcp/message (tools/call)
    MCP-->>Cont: documentação em Markdown (cache Caffeine)
    Cont->>LLM: contexto recuperado
    LLM-->>Dev: resposta baseada no Javadoc oficial
```

---

## 2. Estrutura de diretórios

```text
mcp-language-java-server/
├── docs/
│   ├── .gitkeep                         # Instruções; o ZIP do Javadoc é colocado aqui
│   └── jdk-25*_doc-all.zip              # (não versionado) Javadoc oficial
├── src/
│   ├── main/
│   │   ├── java/com/dev/mcp/
│   │   │   ├── Application.java         # Ponto de entrada Spring Boot
│   │   │   ├── mcp/
│   │   │   │   ├── JdkDocsMcpTools.java # As 3 tools MCP (@Tool)
│   │   │   │   └── McpServerConfig.java # Registro das tools no MCP Server
│   │   │   └── service/
│   │   │       ├── JavadocIndexEntry.java # Record com metadados de um tipo
│   │   │       ├── JavadocParser.java     # Jsoup: HTML → Markdown
│   │   │       └── JavadocService.java    # Índice, busca, cache
│   │   └── resources/
│   │       └── application.properties   # Porta, MCP, caminho do Javadoc
│   └── test/
│       ├── java/com/dev/mcp/
│       │   ├── McpServerIntegrationTest.java
│       │   └── service/JavadocServiceTest.java
│       └── resources/mock-javadoc/api/  # Javadoc "falso" para testes
├── Dockerfile                           # Build multi-stage
├── .dockerignore / .gitignore
├── pom.xml
├── README.md                            # Guia rápido de uso
└── GUIA-DE-IMPLEMENTACAO.md             # Este documento
```

**Separação de responsabilidades:** o pacote `mcp` conhece apenas o protocolo (nomes, descrições e formatação das tools); o pacote `service` conhece apenas o Javadoc. Assim, seria possível trocar o transporte (por exemplo, para `stdio`) sem tocar na lógica de indexação.

---

## Passo 1 — Configuração do projeto Maven ([pom.xml](pom.xml))

| Item | Valor | Motivo |
|---|---|---|
| Parent | `spring-boot-starter-parent` 3.5.7 | Gerencia versões compatíveis e configura plugins |
| Java | `25` (`maven.compiler.release`) | Usa recursos como `_` (variável sem nome) e `getFirst()` |
| Spring AI | BOM `1.0.3` | Alinha as versões dos módulos `spring-ai-*` |
| `spring-boot-starter-web` | — | Tomcat + Spring MVC (camada HTTP) |
| `spring-ai-starter-mcp-server-webmvc` | — | Protocolo MCP + transporte SSE |
| `jsoup` | `1.18.3` | Parsing do HTML do Javadoc com seletores CSS |
| `caffeine` | gerenciada pelo Boot | Cache em memória do Markdown gerado |
| `spring-boot-starter-test` | `test` | JUnit 5, AssertJ, `@SpringBootTest` |
| `spring-boot-maven-plugin` | — | Gera o *fat jar* executável |

> [!NOTE]
> O plano original citava `spring-ai-mcp-server-webmvc-spring-boot-starter`. Na versão GA do Spring AI (1.0+), o artefato oficial passou a se chamar `spring-ai-starter-mcp-server-webmvc`.

---

## Passo 2 — Ponto de entrada ([Application.java](src/main/java/com/dev/mcp/Application.java))

Classe mínima anotada com `@SpringBootApplication`. Ao executar `main`:

1. o Spring faz o *component scan* de `com.dev.mcp`;
2. cria os beans `JavadocParser`, `JavadocService`, `JdkDocsMcpTools` e `McpServerConfig`;
3. executa o `@PostConstruct` do `JavadocService` (indexação);
4. a auto-configuração do Spring AI registra as tools e cria os endpoints `/sse` e `/mcp/message`;
5. o Tomcat sobe na porta 8080, atendendo requisições com **Virtual Threads**.

---

## Passo 3 — Modelo do índice ([JavadocIndexEntry.java](src/main/java/com/dev/mcp/service/JavadocIndexEntry.java))

Um `record` imutável com os metadados de cada tipo:

| Campo | Exemplo |
|---|---|
| `fqcn` | `java.lang.ScopedValue` |
| `simpleName` | `ScopedValue` |
| `packageName` | `java.lang` |
| `moduleName` | `java.base` |
| `kind` | `class` |
| `summary` | `A value that may be safely and efficiently shared...` |
| `htmlFile` | `/app/javadoc/docs/api/java.base/java/lang/ScopedValue.html` |

Por ser imutável, pode ser compartilhado entre threads sem sincronização.

---

## Passo 4 — Parser HTML → Markdown ([JavadocParser.java](src/main/java/com/dev/mcp/service/JavadocParser.java))

É a classe mais importante do ponto de vista de qualidade da resposta. Ela tem quatro blocos:

### 4.1. Parsing do índice global — `parseAllClassesIndex`

Lê `allclasses-index.html`, cujo conteúdo real no JDK 25 é:

```html
<div class="col-first ..."><a href="java.base/java/lang/ScopedValue.html"
     title="class in java.lang">ScopedValue&lt;T&gt;</a></div>
<div class="col-last ..."><div class="block">A value that may be safely...</div></div>
```

Para cada link:

1. valida o `href` e **impede path traversal** (o caminho final precisa ficar dentro de `docs/api`);
2. remove os genéricos do nome (`ScopedValue<T>` → `ScopedValue`);
3. extrai tipo e pacote do `title` com a regex `^(.+?)\s+in\s+([\w.]+)$`;
4. infere o módulo pelo prefixo do caminho (`java.base/...`);
5. lê o resumo da célula `col-last` vizinha.

### 4.2. Parsing da página de uma classe — `parseClassDetails`

Monta o Markdown nesta ordem:

1. **Cabeçalho:** título `h1`, módulo, pacote e FQCN;
2. **Assinatura** do tipo (`div.type-signature`) em bloco ` ```java `;
3. **Descrição e notas** da classe — **omitidas quando há filtro de método**, para economizar tokens;
4. **Construtores, Métodos, Constantes de Enum e Campos** (`section.*-details section.detail`), filtrados por `methodName` quando informado. O filtro compara com o `<h3>` (nome) e o `id` (que contém a assinatura, ex.: `where(java.lang.ScopedValue,T)`);
5. aviso se o filtro não encontrou nenhum membro;
6. **truncamento inteligente**.

### 4.3. Conversão genérica — `renderNode`

Percorre recursivamente o DOM convertendo tags:

| HTML | Markdown |
|---|---|
| `<pre>` | bloco ` ```java ` |
| `<code>` | `` `código` `` |
| `<p>` | parágrafo |
| `<ul>`, `<ol>`, `<li>` | lista `- ` |
| `<strong>`, `<b>` | `**negrito**` |
| `<em>`, `<i>` | `*itálico*` |
| `<h2>`–`<h4>` | `#### título` |
| demais (`<a>`, `<span>`...) | apenas o texto |

Espaços não-quebráveis (`&nbsp;`, muito usados em assinaturas) são trocados por espaços comuns.

### 4.4. Truncamento inteligente — `truncateSmartly`

Se o Markdown passar de `jdk.docs.max-response-chars` (15.000 por padrão):

1. corta na última quebra de linha antes do limite (para não partir frases ao meio);
2. adiciona um aviso pedindo à LLM que chame a tool novamente com `methodName`.

Isso evita estourar a janela de contexto em classes enormes como `java.awt.Component` ou `java.lang.String`.

---

## Passo 5 — Serviço de indexação e busca ([JavadocService.java](src/main/java/com/dev/mcp/service/JavadocService.java))

### 5.1. Inicialização (`@PostConstruct initializeIndex`)

1. Se `jdk.docs.path` não existir, registra um **aviso** e segue com índice vazio (o servidor não cai).
2. Chama o parser e popula um `ConcurrentHashMap<String, JavadocIndexEntry>` (chave = FQCN).
3. Registra no log: `Indexed N JDK 25 types from '...' in X ms.` — mensagem usada para validar o contêiner.

### 5.2. Busca (`searchClasses`)

1. Normaliza a consulta (`trim` + minúsculas com `Locale.ROOT`).
2. Filtra tipos cujo nome simples, FQCN ou resumo contém o termo.
3. Ordena por relevância (menor = melhor) e depois alfabeticamente:

| Pontuação | Critério |
|---|---|
| 0 | nome simples ou FQCN idêntico |
| 1 | nome simples começa com o termo |
| 2 | nome simples contém o termo |
| 3 | apenas o FQCN (pacote) contém o termo |
| 4 | apenas o resumo contém o termo |

4. Limita a `jdk.docs.max-search-results` itens (30).

### 5.3. Detalhes (`getClassDetails`)

1. Valida a entrada.
2. Resolve o nome em três tentativas: FQCN exato → FQCN sem diferenciar maiúsculas → nome simples **não ambíguo** (`ScopedValue` resolve; `List` não, pois existe em `java.util` e `java.awt`).
3. Se não resolver, responde com **sugestões** ("Did you mean...?").
4. Consulta o **cache Caffeine** com a chave `fqcn#metodo`. Em caso de *miss*, lê o HTML e gera o Markdown. Erros viram mensagens de texto, pois a tool sempre deve responder algo útil.

### 5.4. Pacotes por módulo (`listPackagesByModule`)

Agrupa pacotes em `TreeMap<String, TreeSet<String>>` (ordem alfabética), com filtro opcional por módulo.

---

## Passo 6 — Ferramentas MCP ([JdkDocsMcpTools.java](src/main/java/com/dev/mcp/mcp/JdkDocsMcpTools.java))

| Tool | Parâmetros | Retorno |
|---|---|---|
| `search_jdk25_classes` | `query` | Lista de FQCN, tipo, módulo e resumo |
| `get_jdk25_class_details` | `fullyQualifiedClassName`, `methodName` (opcional) | Documentação completa em Markdown |
| `list_jdk25_packages` | `moduleName` (opcional) | Pacotes agrupados por módulo |

**Por que duas etapas (buscar → detalhar)?** Se a busca devolvesse o conteúdo completo de várias classes, a resposta seria enorme e lenta. Primeiro a LLM descobre o nome exato; depois pede os detalhes de **uma** classe.

> [!IMPORTANT]
> Os textos de `name`, `description` e `@ToolParam` foram mantidos **em inglês** de propósito: eles são lidos pela LLM e funcionam como o "prompt" da ferramenta. Modelos seguem melhor instruções em inglês, e os nomes das tools são o contrato com o cliente MCP.

---

## Passo 7 — Registro das ferramentas ([McpServerConfig.java](src/main/java/com/dev/mcp/mcp/McpServerConfig.java))

O bean `ToolCallbackProvider` é criado com `MethodToolCallbackProvider`, que:

1. inspeciona os métodos `@Tool` via reflexão;
2. gera nome, descrição e **JSON Schema** dos parâmetros;
3. é detectado pela auto-configuração do Spring AI, que publica as tools (log: `Registered tools: 3`).

---

## Passo 8 — Configuração ([application.properties](src/main/resources/application.properties))

| Propriedade | Valor | Descrição |
|---|---|---|
| `server.port` | `8080` | Porta HTTP |
| `spring.threads.virtual.enabled` | `true` | Virtual Threads para cada requisição |
| `spring.ai.mcp.server.name` | `jdk25-docs-server` | Nome anunciado ao cliente |
| `spring.ai.mcp.server.type` | `SYNC` | Tools síncronas |
| `spring.ai.mcp.server.sse-endpoint` | `/sse` | Stream SSE (servidor → cliente) |
| `spring.ai.mcp.server.sse-message-endpoint` | `/mcp/message` | JSON-RPC (cliente → servidor) |
| `jdk.docs.path` | `/app/javadoc/docs/api` | Local do Javadoc extraído |
| `jdk.docs.max-response-chars` | `15000` | Limite antes de truncar |
| `jdk.docs.max-search-results` | `30` | Máximo de resultados da busca |
| `jdk.docs.cache-max-size` | `500` | Tamanho do cache LRU |

Qualquer propriedade pode ser sobrescrita, por exemplo: `docker run -e JDK_DOCS_MAX_RESPONSE_CHARS=8000 ...`.

---

## Passo 9 — Testes automatizados

Os testes usam um **Javadoc falso** em `src/test/resources/mock-javadoc/api/`, que replica as classes CSS do Javadoc real com apenas 4 tipos. Assim rodam em segundos e sem o ZIP oficial.

### [JavadocServiceTest.java](src/test/java/com/dev/mcp/service/JavadocServiceTest.java) (unitário, sem Spring)

| Teste | O que valida |
|---|---|
| `shouldIndexAllMockClasses` | 4 tipos indexados |
| `shouldSearchClassesRankedByRelevance` | FQCN, módulo, tipo e remoção de genéricos |
| `shouldExtractFullClassDetailsAsMarkdown` | título, assinatura, exemplo `<pre>`, métodos |
| `shouldFilterByMethodName` | filtro por `methodName` |
| `shouldTruncateLargeOutputSmartly` | truncamento com aviso |
| `shouldSuggestMatchesWhenClassNotFound` | sugestões para nomes incompletos |
| `shouldListPackagesGroupedByModule` | agrupamento e filtro por módulo |

### [McpServerIntegrationTest.java](src/test/java/com/dev/mcp/McpServerIntegrationTest.java) (contexto Spring completo)

| Teste | O que valida |
|---|---|
| `shouldRegisterAllMcpTools` | as 3 tools registradas com os nomes corretos |
| `shouldExecuteSearchAndDetailTools` | fluxo ponta a ponta buscar → detalhar → listar |

Executar:

```bash
mvn test
```

---

## Passo 10 — Contêiner Docker ([Dockerfile](Dockerfile))

Build **multi-stage** em 3 estágios:

```mermaid
flowchart LR
    A["Estágio 1: builder<br/>maven:3.9-eclipse-temurin-25<br/>mvn package"] -->|app.jar| C["Estágio 3: runtime<br/>eclipse-temurin:25-jre-alpine"]
    B["Estágio 2: docs-extractor<br/>alpine:3.20<br/>unzip"] -->|/extracted| C
```

1. **builder:** copia primeiro o `pom.xml` e roda `dependency:go-offline` (camada em cache); depois copia `src` e gera o JAR.
2. **docs-extractor:** copia `docs/jdk-25*_doc-all.zip` (curinga aceita qualquer patch) e descompacta em `/extracted/docs/api`.
3. **runtime:** apenas JRE 25 + `app.jar` + Javadoc. Flags `-XX:+UseContainerSupport` e `-XX:MaxRAMPercentage=75.0` fazem a JVM respeitar os limites do contêiner.

Comandos:

```bash
docker build -t local/jdk25-mcp-server:1.0 .
docker run -d --name jdk25-mcp -p 8080:8080 --restart unless-stopped local/jdk25-mcp-server:1.0
docker logs -f jdk25-mcp   # procure por "Indexed N JDK 25 types"
```

---

## Passo 11 — Integração com o Continue (VS Code)

Em `~/.continue/config.yaml`:

```yaml
name: Local Config
version: 1.0.0
schema: v1

mcpServers:
  - name: JDK 25 Docs
    type: sse
    url: http://localhost:8080/sse
```

Ao salvar, o Continue abre a conexão SSE, executa `initialize` e `tools/list`, e passa a oferecer as 3 tools à LLM (use o modo *Agent* com um modelo que suporte *tool calling*).

Teste sugerido no chat:

> *"Consulte a documentação do JDK 25 e me explique como funciona a classe `java.lang.ScopedValue` e quais são seus principais métodos."*

---

## Correções aplicadas durante a implementação

| Problema | Causa | Correção |
|---|---|---|
| `docker build` falhava em `COPY docs/jdk-25_doc-all.zip` | O arquivo baixado se chamava `jdk-25.0.5.0.2_doc-all.zip` | Curinga `docs/jdk-25*_doc-all.zip` no `Dockerfile` e no `.dockerignore` |
| Classes genéricas indexadas como `java.lang.ScopedValue<T>` | No JDK 25, o texto do link inclui `<T>` | `parseAllClassesIndex` remove tudo a partir de `<` no nome |

---

## Recursos do Java moderno utilizados

| Recurso | Onde | Versão |
|---|---|---|
| `record` | `JavadocIndexEntry` | Java 16 |
| Pattern matching para `instanceof` | `JavadocParser.renderNode` | Java 16 |
| `switch` com setas e múltiplos rótulos | `JavadocParser.renderNode` | Java 14 |
| `Stream.toList()` | `JavadocService` | Java 16 |
| `List.getFirst()` (Sequenced Collections) | `JavadocService.resolveEntry` | Java 21 |
| Virtual Threads | `spring.threads.virtual.enabled` | Java 21 |
| Variável sem nome `_` em lambdas | `markdownCache.get(cacheKey, _ -> ...)` | Java 22 |

---

## Solução de problemas

| Sintoma | Verificação |
|---|---|
| Log `JDK 25 Javadoc directory not found` | O ZIP estava em `docs/` no momento do build? Rode `docker exec jdk25-mcp ls /app/javadoc/docs/api` |
| `No JDK 25 classes found ... (indexed types: 0)` | Índice vazio — mesmo problema acima |
| Continue não mostra as tools | Contêiner rodando? `curl -N http://localhost:8080/sse` deve abrir um stream com o evento `endpoint` |
| Respostas cortadas | Esperado para classes grandes; use `methodName` ou aumente `JDK_DOCS_MAX_RESPONSE_CHARS` |
| Porta 8080 ocupada | Use `-p 9090:8080` e ajuste a URL no Continue para `http://localhost:9090/sse` |
