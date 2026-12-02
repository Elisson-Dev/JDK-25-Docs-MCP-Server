package com.dev.mcp;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Ponto de entrada do <b>MCP Server de Documentação do JDK 25</b>.
 *
 * <h2>O que acontece quando a aplicação sobe</h2>
 * <ol>
 *   <li>O Spring Boot inicializa o contêiner de injeção de dependências e faz o
 *       <i>component scan</i> a partir do pacote {@code com.dev.mcp}, encontrando
 *       {@link com.dev.mcp.service.JavadocParser}, {@link com.dev.mcp.service.JavadocService},
 *       {@link com.dev.mcp.mcp.JdkDocsMcpTools} e {@link com.dev.mcp.mcp.McpServerConfig}.</li>
 *   <li>O {@code JavadocService} executa seu método {@code @PostConstruct}, que lê o
 *       arquivo {@code allclasses-index.html} do Javadoc e monta o índice em memória.</li>
 *   <li>A auto-configuração do <b>Spring AI MCP Server (WebMVC)</b> detecta o bean
 *       {@code ToolCallbackProvider} e registra as ferramentas (tools) MCP.</li>
 *   <li>O Tomcat embutido sobe na porta {@code 8080} (ver {@code application.properties}),
 *       expondo os endpoints {@code GET /sse} (canal de eventos servidor → cliente) e
 *       {@code POST /mcp/message} (mensagens JSON-RPC 2.0 cliente → servidor).</li>
 *   <li>Como {@code spring.threads.virtual.enabled=true}, cada requisição HTTP é atendida
 *       por uma <i>Virtual Thread</i> do Java 25, permitindo muitas conexões SSE
 *       simultâneas sem bloquear threads de plataforma.</li>
 * </ol>
 */
@SpringBootApplication
public class Application {

    /**
     * Inicia a aplicação Spring Boot.
     *
     * @param args argumentos de linha de comando; podem sobrescrever propriedades,
     *             por exemplo {@code --jdk.docs.path=/caminho/para/docs/api}
     */
    public static void main(String[] args) {
        SpringApplication.run(Application.class, args);
    }
}
