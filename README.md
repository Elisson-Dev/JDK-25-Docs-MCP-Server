# JDK 25 Docs MCP Server

Servidor **Model Context Protocol (MCP)** local, escrito em **Java 25**, que coloca a **documentação oficial do JDK 25** à disposição do assistente de IA **Continue** no VS Code. Tudo roda **offline**, dentro de um contêiner Docker.

> 📘 Este README é um guia de uso e uma visão geral didática. A explicação técnica do código, arquivo por arquivo, está no **[Guia de Implementação](GUIA-DE-IMPLEMENTACAO.md)**.

---

## Sumário

1. [Para que serve este projeto?](#1-para-que-serve-este-projeto)
2. [Conceitos básicos](#2-conceitos-básicos)
3. [Como funciona, em 4 etapas](#3-como-funciona-em-4-etapas)
4. [Ferramentas MCP expostas](#4-ferramentas-mcp-expostas)
5. [Estrutura do projeto](#5-estrutura-do-projeto)
6. [Estrutura UML](#6-estrutura-uml)
7. [Pré-requisitos](#7-pré-requisitos)
8. [Passo a passo: adicionar o `jdk-25*_doc-all.zip`](#8-passo-a-passo-adicionar-o-jdk-25_doc-allzip)
9. [Build e execução com Docker](#9-build-e-execução-com-docker)
10. [Execução local (sem Docker)](#10-execução-local-sem-docker)
11. [Integração com o Continue (VS Code)](#11-integração-com-o-continue-vs-code)
12. [Testes automatizados](#12-testes-automatizados)
13. [Configurações disponíveis](#13-configurações-disponíveis)
14. [Solução de problemas](#14-solução-de-problemas)

---

## 1. Para que serve este projeto?

Modelos de linguagem (LLMs) são treinados com dados até uma certa data. Por isso, quando você pergunta sobre APIs recentes do Java, como `ScopedValue`, `StableValue` ou `Gatherers`, o modelo pode:

- não conhecer a API;
- confundir a API com versões antigas (*preview*) cujas assinaturas mudaram;
- **inventar** métodos que não existem (a chamada "alucinação").

Este projeto resolve isso dando à IA acesso direto ao **Javadoc oficial do JDK 25**. É como entregar ao assistente o manual oficial do Java e ensiná-lo a consultá-lo antes de responder.

| Sem este servidor | Com este servidor |
|---|---|
| A LLM responde "de memória" | A LLM consulta o Javadoc oficial antes de responder |
| Risco de APIs inventadas ou desatualizadas | Assinaturas e descrições exatas do JDK 25 |
| Depende do que o modelo aprendeu no treinamento | Funciona offline, com a documentação embutida no contêiner |

---

## 2. Conceitos básicos

| Termo | Explicação simples |
|---|---|
| **MCP (Model Context Protocol)** | Protocolo aberto que padroniza a forma como assistentes de IA usam ferramentas externas. Funciona como uma "tomada universal" entre a IA e outros sistemas. |
| **Tool (ferramenta)** | Função que o servidor oferece e que a LLM decide chamar sozinha, por exemplo "buscar classe". |
| **JSON-RPC 2.0** | Formato das mensagens trocadas: um JSON com `method` (ex.: `tools/call`) e `params`. |
| **SSE (Server-Sent Events)** | Conexão HTTP que fica aberta para o servidor enviar respostas ao cliente. O cliente envia pedidos por `POST` e recebe as respostas pelo stream SSE. |
| **Javadoc** | Documentação HTML gerada a partir dos comentários do código-fonte do Java. A Oracle distribui a versão completa do JDK em um arquivo `.zip`. |
| **FQCN** | *Fully Qualified Class Name*, o nome completo da classe com o pacote, ex.: `java.lang.ScopedValue`. |
| **Continue** | Extensão do VS Code que integra LLMs ao editor e atua como **cliente MCP**. |

---

## 3. Como funciona, em 4 etapas

```mermaid
flowchart LR
    A["1. Build<br/>Docker extrai o<br/>Javadoc do ZIP"] --> B["2. Inicialização<br/>servidor indexa ~5.000<br/>tipos em memória"]
    B --> C["3. Consulta<br/>LLM chama uma tool<br/>via Continue"]
    C --> D["4. Resposta<br/>HTML convertido em<br/>Markdown limpo"]
```

1. **Build:** ao rodar `docker build`, o ZIP do Javadoc é descompactado dentro da imagem e o código Java é compilado.
2. **Inicialização:** quando o contêiner sobe, o servidor lê o arquivo `allclasses-index.html` e monta um **índice em memória** com todas as classes do JDK, o que leva poucos segundos.
3. **Consulta:** você pergunta algo no chat do Continue; a LLM percebe que precisa da documentação e chama uma *tool* do servidor.
4. **Resposta:** o servidor abre somente o HTML da classe pedida, remove menus, scripts e CSS, e devolve um **Markdown enxuto** com assinatura, descrição e métodos. O resultado fica em **cache** para as próximas consultas.

---

## 4. Ferramentas MCP expostas

| Tool | Parâmetros | O que faz | Exemplo de uso pela LLM |
|---|---|---|---|
| `search_jdk25_classes` | `query` | Busca classes, interfaces, records, enums e anotações pelo nome, pacote ou palavra-chave, com resultados ordenados por relevância. | `query="Gatherer"` |
| `get_jdk25_class_details` | `fullyQualifiedClassName`, `methodName` (opcional) | Retorna a documentação completa da classe em Markdown. Com `methodName`, retorna só o método pedido. As respostas são limitadas a 15.000 caracteres. | `fullyQualifiedClassName="java.lang.ScopedValue"`, `methodName="where"` |
| `list_jdk25_packages` | `moduleName` (opcional) | Lista os pacotes agrupados por módulo. | `moduleName="java.net.http"` |

> [!TIP]
> As ferramentas foram desenhadas para uso em **duas etapas**: primeiro a LLM **busca** o nome exato da classe e depois pede os **detalhes** de uma única classe. Isso mantém as respostas pequenas e rápidas.

---

## 5. Estrutura do projeto

```text
mcp-language-java-server/
├── docs/
│   ├── .gitkeep                           # Mantém a pasta no Git
│   └── jdk-25*_doc-all.zip                # ⬅ VOCÊ ADICIONA ESTE ARQUIVO (seção 8)
├── src/
│   ├── main/
│   │   ├── java/com/dev/mcp/
│   │   │   ├── Application.java           # Inicia o Spring Boot
│   │   │   ├── mcp/                       # Camada de protocolo MCP
│   │   │   │   ├── JdkDocsMcpTools.java   #   As 3 tools (@Tool)
│   │   │   │   └── McpServerConfig.java   #   Registra as tools no servidor
│   │   │   └── service/                   # Camada de domínio (Javadoc)
│   │   │       ├── JavadocIndexEntry.java #   Dados de uma classe indexada
│   │   │       ├── JavadocParser.java     #   Lê HTML e gera Markdown (Jsoup)
│   │   │       └── JavadocService.java    #   Índice, busca e cache
│   │   └── resources/
│   │       └── application.properties     # Porta, endpoints, limites
│   └── test/                              # Testes + Javadoc "falso" de exemplo
├── Dockerfile                             # Build em 3 estágios
├── pom.xml                                # Dependências Maven
├── README.md                              # Este arquivo
└── GUIA-DE-IMPLEMENTACAO.md               # Detalhes técnicos do código
```

**Responsabilidade de cada camada:**

- **`mcp`**: cuida da comunicação com a IA (nomes, descrições e formato das respostas das tools).
- **`service`**: entende o Javadoc (indexar, buscar e converter HTML em Markdown).

Como as camadas são independentes, é possível trocar uma sem mexer na outra.

---

## 6. Estrutura UML

### 6.1. Diagrama de componentes

Mostra as grandes peças do sistema e como se conectam.

```mermaid
flowchart TB
    subgraph HOST["Host local (PC do desenvolvedor)"]
        VS["VS Code"] --> CT["Extensão Continue<br/>(cliente MCP)"]
    end

    subgraph CONT["Contêiner Docker: jdk25-mcp"]
        TR["Transporte HTTP/SSE<br/>Spring AI MCP Server WebMVC<br/>GET /sse e POST /mcp/message"]
        TL["JdkDocsMcpTools<br/>(camada MCP)"]
        SV["JavadocService<br/>(índice + cache Caffeine)"]
        PR["JavadocParser<br/>(Jsoup)"]
        DB[("Javadoc JDK 25<br/>/app/javadoc/docs/api")]
        TR -->|"JSON-RPC 2.0"| TL
        TL --> SV
        SV --> PR
        PR -->|"lê arquivos .html"| DB
    end

    CT -->|"HTTP porta 8080"| TR
```

### 6.2. Diagrama de classes

Mostra as classes Java, seus atributos e métodos principais e como dependem umas das outras.

```mermaid
classDiagram
    direction LR

    class Application {
        +main(args) void
    }

    class McpServerConfig {
        +jdkDocsToolCallbackProvider(tools) ToolCallbackProvider
    }

    class JdkDocsMcpTools {
        -javadocService : JavadocService
        +searchJdk25Classes(query) String
        +getJdk25ClassDetails(fqcn, methodName) String
        +listJdk25Packages(moduleName) String
    }

    class JavadocService {
        -parser : JavadocParser
        -docsApiPath : Path
        -classIndex : ConcurrentHashMap
        -markdownCache : Cache
        +initializeIndex() void
        +searchClasses(query) List~JavadocIndexEntry~
        +getClassDetails(fqcn, methodName) String
        +listPackagesByModule(moduleFilter) Map
        +getIndexedClassCount() int
    }

    class JavadocParser {
        +parseAllClassesIndex(apiRoot) List~JavadocIndexEntry~
        +parseClassDetails(entry, filter, maxChars) String
        -renderNode(node, out) void
        -truncateSmartly(content, maxChars, fqcn) String
    }

    class JavadocIndexEntry {
        <<record>>
        +fqcn : String
        +simpleName : String
        +packageName : String
        +moduleName : String
        +kind : String
        +summary : String
        +htmlFile : Path
    }

    class ToolCallbackProvider {
        <<interface>>
    }

    McpServerConfig ..> JdkDocsMcpTools : registra
    McpServerConfig ..> ToolCallbackProvider : cria
    JdkDocsMcpTools --> JavadocService : usa
    JavadocService --> JavadocParser : usa
    JavadocService "1" o-- "*" JavadocIndexEntry : indexa
    JavadocParser ..> JavadocIndexEntry : cria
```

### 6.3. Diagrama de sequência: uma pergunta no chat

Mostra a ordem das mensagens quando o desenvolvedor faz uma pergunta.

```mermaid
sequenceDiagram
    actor Dev as Desenvolvedor
    participant Cont as Continue (VS Code)
    participant LLM
    participant Tools as JdkDocsMcpTools
    participant Svc as JavadocService
    participant Parser as JavadocParser

    Dev->>Cont: "Como usar ScopedValue no Java 25?"
    Cont->>LLM: prompt + lista de tools disponíveis
    LLM-->>Cont: chamar search_jdk25_classes("ScopedValue")
    Cont->>Tools: POST /mcp/message (tools/call)
    Tools->>Svc: searchClasses("ScopedValue")
    Svc-->>Tools: [java.lang.ScopedValue, ...]
    Tools-->>Cont: lista em Markdown (via SSE)
    Cont->>LLM: resultado da busca
    LLM-->>Cont: chamar get_jdk25_class_details("java.lang.ScopedValue")
    Cont->>Tools: POST /mcp/message (tools/call)
    Tools->>Svc: getClassDetails(...)
    alt já está no cache
        Svc-->>Tools: Markdown do cache
    else primeira consulta
        Svc->>Parser: parseClassDetails(entry)
        Parser-->>Svc: Markdown gerado
    end
    Tools-->>Cont: documentação em Markdown (via SSE)
    Cont->>LLM: contexto da documentação
    LLM-->>Dev: resposta baseada no Javadoc oficial
```

### 6.4. Diagrama de implantação: build Docker em 3 estágios

Mostra como a imagem é montada e o que chega ao contêiner final.

```mermaid
flowchart LR
    subgraph S1["Estágio 1: builder<br/>maven:3.9-eclipse-temurin-25"]
        P["pom.xml + src/"] --> J["mvn package<br/>→ app.jar"]
    end
    subgraph S2["Estágio 2: docs-extractor<br/>alpine:3.20"]
        Z["docs/jdk-25*_doc-all.zip"] --> U["unzip<br/>→ /extracted/docs/api"]
    end
    subgraph S3["Estágio 3: runtime<br/>eclipse-temurin:25-jre-alpine"]
        R["/app/app.jar<br/>/app/javadoc/docs/api<br/>porta 8080"]
    end
    J --> R
    U --> R
```

> [!NOTE]
> Maven, código-fonte e o ZIP original **não** chegam à imagem final, que fica menor e mais segura. Os estágios 1 e 2 são independentes: se você mudar só o código Java, o Docker reaproveita do cache a camada com o Javadoc já extraído.

---

## 7. Pré-requisitos

| Ferramenta | Versão | Para quê |
|---|---|---|
| Docker (ou Podman) | recente | Construir e executar o contêiner |
| Arquivo `jdk-25*_doc-all.zip` | JDK 25 | Documentação oficial (seção 8) |
| VS Code + extensão Continue | recente | Cliente que conversa com o servidor |
| JDK 25 + Maven 3.9+ | *opcional* | Apenas para rodar testes ou executar sem Docker |

---

## 8. Passo a passo: adicionar o `jdk-25*_doc-all.zip`

O Javadoc oficial **não é versionado no Git** porque o arquivo tem cerca de 55 MB e a Oracle exige que cada pessoa aceite a licença antes de baixar. Por isso, cada desenvolvedor precisa baixá-lo e colocá-lo na pasta `docs/`.

### Passo 1: baixar o arquivo no site da Oracle

1. Acesse a página **[Java SE Development Kit 25 Documentation Downloads](https://www.oracle.com/java/technologies/javase-jdk25-doc-downloads.html)**.
2. Clique no link de download do arquivo `.zip` (ex.: `jdk-25.0.5.0.2_doc-all.zip`).
3. Leia e **aceite** o *Java SE Development Kit 25 Documentation License Agreement*.
4. Se solicitado, entre com uma **conta Oracle** (o cadastro é gratuito).
5. Aguarde o download terminar. O arquivo normalmente vai para a pasta `~/Downloads`.

> [!IMPORTANT]
> Baixe a documentação do **JDK 25**. Arquivos de outras versões (ex.: `jdk-21_doc-all.zip`) não seguem o padrão `jdk-25*` e serão ignorados pelo `Dockerfile`.

### Passo 2: conferir o nome do arquivo

O `Dockerfile` procura qualquer arquivo que siga o padrão:

```text
jdk-25*_doc-all.zip
```

| Nome do arquivo | Aceito? |
|---|---|
| `jdk-25_doc-all.zip` | ✅ |
| `jdk-25.0.5.0.2_doc-all.zip` | ✅ |
| `jdk-25.0.1_doc-all.zip` | ✅ |
| `jdk-25_doc-all (1).zip` (cópia duplicada do navegador) | ❌ renomeie |
| `jdk-21_doc-all.zip` | ❌ versão errada |

### Passo 3: mover o arquivo para a pasta `docs/` do projeto

**Linux / macOS (terminal):**

```bash
# Entre na raiz do projeto
cd ~/workspace/mcp-language-java-server

# Mova o arquivo baixado para docs/
mv ~/Downloads/jdk-25*_doc-all.zip docs/
```

**Windows (PowerShell):**

```powershell
cd $HOME\workspace\mcp-language-java-server
Move-Item $HOME\Downloads\jdk-25*_doc-all.zip .\docs\
```

**Pelo VS Code:** arraste o arquivo do gerenciador de arquivos para a pasta `docs/` no Explorer do VS Code.

### Passo 4: verificar se ficou no lugar certo

```bash
ls -lh docs/
```

Resultado esperado:

```text
-rw-r--r-- 1 user user   74 ... .gitkeep
-rw-rw-r-- 1 user user  55M ... jdk-25.0.5.0.2_doc-all.zip
```

### Passo 5: validar o conteúdo do ZIP

O servidor espera encontrar o arquivo `docs/api/allclasses-index.html` dentro do ZIP:

```bash
unzip -l docs/jdk-25*_doc-all.zip | grep allclasses-index.html
```

Resultado esperado:

```text
   ...  docs/api/allclasses-index.html
```

Se essa linha aparecer, o arquivo está correto. Depois da extração no Docker, ele fica em `/app/javadoc/docs/api/allclasses-index.html`, que é exatamente o caminho configurado em `jdk.docs.path`.

### Passo 6: confirmar que o ZIP não será enviado ao Git

```bash
git status --short docs/
```

Nenhuma linha com `.zip` deve aparecer, porque o `.gitignore` ignora `docs/*.zip`.

> [!WARNING]
> Mantenha **apenas um** arquivo `jdk-25*_doc-all.zip` na pasta `docs/`. Se houver dois (ex.: versões de patch diferentes), o comando `unzip` do `Dockerfile` vai interpretar o segundo arquivo como um filtro e a extração vai falhar ou ficar incompleta. Apague as versões antigas antes do build.

Pronto! Agora você pode construir a imagem.

---

## 9. Build e execução com Docker

```bash
# 1. Construir a imagem (a primeira vez demora mais por causa do download das dependências)
docker build -t local/jdk25-mcp-server:1.0 .

# 2. Executar o contêiner em segundo plano na porta 8080
docker run -d \
  --name jdk25-mcp \
  -p 8080:8080 \
  --restart unless-stopped \
  local/jdk25-mcp-server:1.0

# 3. Acompanhar os logs
docker logs -f jdk25-mcp
```

**Como saber se deu certo?** Procure nos logs duas linhas parecidas com estas:

```text
... JavadocService : Indexed 5xxx JDK 25 types from '/app/javadoc/docs/api' in 1234 ms.
... TomcatWebServer : Tomcat started on port 8080 (http)
```

Teste rápido do endpoint SSE (pressione `Ctrl+C` para sair):

```bash
curl -N http://localhost:8080/sse
# Esperado: event:endpoint  data:/mcp/message?sessionId=...
```

Comandos úteis:

| Ação | Comando |
|---|---|
| Parar | `docker stop jdk25-mcp` |
| Iniciar novamente | `docker start jdk25-mcp` |
| Remover o contêiner | `docker rm -f jdk25-mcp` |
| Reconstruir após mudanças | `docker rm -f jdk25-mcp && docker build -t local/jdk25-mcp-server:1.0 .` e depois o `docker run` |

---

## 10. Execução local (sem Docker)

Útil durante o desenvolvimento. Requer JDK 25 e Maven.

```bash
# 1. Extrair o Javadoc em uma pasta qualquer
mkdir -p /tmp/jdk25-javadoc
unzip -q docs/jdk-25*_doc-all.zip -d /tmp/jdk25-javadoc

# 2. Executar apontando para a pasta docs/api extraída
mvn spring-boot:run -Dspring-boot.run.arguments="--jdk.docs.path=/tmp/jdk25-javadoc/docs/api"
```

---

## 11. Integração com o Continue (VS Code)

1. Abra o VS Code e clique no ícone do **Continue** na barra lateral.
2. Clique na **engrenagem** para abrir o arquivo de configuração.
3. Adicione o servidor MCP:

**`~/.continue/config.yaml` (formato atual):**

```yaml
name: Local Config
version: 1.0.0
schema: v1

mcpServers:
  - name: JDK 25 Docs
    type: sse
    url: http://localhost:8080/sse
```

**`~/.continue/config.json` (formato legado):**

```json
{
  "experimental": {
    "modelContextProtocolServers": [
      {
        "transport": {
          "type": "sse",
          "url": "http://localhost:8080/sse"
        }
      }
    ]
  }
}
```

4. Salve o arquivo. O Continue conecta automaticamente e descobre as 3 ferramentas.
5. No chat, use o modo **Agent** com um modelo que suporte *tool calling* e faça um teste:

> *"Consulte a documentação do JDK 25 e me explique como funciona a classe `java.lang.ScopedValue` e quais são seus principais métodos."*

Enquanto isso, rode `docker logs -f jdk25-mcp` para ver as chamadas chegando, por exemplo `MCP tool invoked: search_jdk25_classes(query='ScopedValue')`.

---

## 12. Testes automatizados

Os testes **não** precisam do ZIP oficial: eles usam um Javadoc "falso" com 4 classes em `src/test/resources/mock-javadoc/api/`.

```bash
mvn test
```

| Classe de teste | Tipo | O que verifica |
|---|---|---|
| `JavadocServiceTest` | Unitário (7 testes) | Indexação, busca, Markdown, filtro por método, truncamento, sugestões, pacotes |
| `McpServerIntegrationTest` | Integração (2 testes) | Registro das 3 tools no MCP Server e execução ponta a ponta |

---

## 13. Configurações disponíveis

Definidas em [`application.properties`](src/main/resources/application.properties). Podem ser sobrescritas com variáveis de ambiente no `docker run`, por exemplo `-e JDK_DOCS_MAX_RESPONSE_CHARS=8000`.

| Propriedade | Variável de ambiente | Padrão | Descrição |
|---|---|---|---|
| `server.port` | `SERVER_PORT` | `8080` | Porta HTTP |
| `jdk.docs.path` | `JDK_DOCS_PATH` | `/app/javadoc/docs/api` | Pasta do Javadoc extraído |
| `jdk.docs.max-response-chars` | `JDK_DOCS_MAX_RESPONSE_CHARS` | `15000` | Tamanho máximo de uma resposta de detalhes |
| `jdk.docs.max-search-results` | `JDK_DOCS_MAX_SEARCH_RESULTS` | `30` | Máximo de resultados da busca |
| `jdk.docs.cache-max-size` | `JDK_DOCS_CACHE_MAX_SIZE` | `500` | Quantidade de páginas mantidas em cache |

---

## 14. Solução de problemas

| Sintoma | Causa provável | Solução |
|---|---|---|
| `docker build` falha com `"/docs/jdk-25..._doc-all.zip": not found` | O ZIP não está em `docs/` ou o nome não segue o padrão | Refaça os passos 2 a 4 da [seção 8](#8-passo-a-passo-adicionar-o-jdk-25_doc-allzip) |
| Erro no `unzip` durante o build | Há mais de um ZIP em `docs/` | Deixe apenas um arquivo `jdk-25*_doc-all.zip` |
| Log `JDK 25 Javadoc directory not found` | Javadoc não foi extraído para o caminho esperado | `docker exec jdk25-mcp ls /app/javadoc/docs/api` para conferir |
| Tool responde `indexed types: 0` | Índice vazio (mesma causa acima) | Verifique o ZIP com o passo 5 da seção 8 e reconstrua a imagem |
| Continue não mostra as ferramentas | Contêiner parado ou URL errada | `docker ps` e `curl -N http://localhost:8080/sse` |
| Porta 8080 já em uso | Outro serviço ocupa a porta | Use `-p 9090:8080` e a URL `http://localhost:9090/sse` no Continue |
| Resposta termina com "Output truncated" | Classe muito grande (comportamento esperado) | Peça um método específico (`methodName`) ou aumente `JDK_DOCS_MAX_RESPONSE_CHARS` |

---

📘 Para entender **como** cada parte do código foi implementada, veja o **[Guia de Implementação](GUIA-DE-IMPLEMENTACAO.md)**.
