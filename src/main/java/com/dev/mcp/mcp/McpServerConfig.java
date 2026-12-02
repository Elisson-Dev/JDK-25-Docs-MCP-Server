package com.dev.mcp.mcp;

import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Configuração que conecta as ferramentas de documentação ao <b>Spring AI MCP Server</b>.
 *
 * <h2>Como funciona o registro das tools</h2>
 * <ol>
 *   <li>A classe {@link JdkDocsMcpTools} possui métodos anotados com {@code @Tool}.</li>
 *   <li>O {@link MethodToolCallbackProvider} inspeciona esses métodos via reflexão e, para
 *       cada um, gera um {@code ToolCallback} contendo: nome, descrição e o
 *       <i>JSON Schema</i> dos parâmetros (derivado das anotações {@code @ToolParam}).</li>
 *   <li>A auto-configuração {@code McpServerAutoConfiguration} do Spring AI procura beans do
 *       tipo {@link ToolCallbackProvider} no contexto e os publica como tools MCP.
 *       No log de inicialização aparece a linha {@code "Registered tools: 3"}.</li>
 *   <li>Quando um cliente MCP (ex.: Continue) envia {@code tools/list}, recebe esses
 *       metadados; quando envia {@code tools/call}, o Spring AI converte os argumentos JSON
 *       e invoca o método Java correspondente.</li>
 * </ol>
 */
@Configuration
public class McpServerConfig {

    /**
     * Expõe os métodos {@code @Tool} de {@link JdkDocsMcpTools} como ferramentas MCP.
     *
     * @param jdkDocsMcpTools bean com as implementações das ferramentas
     * @return provedor de callbacks consumido pela auto-configuração do MCP Server
     */
    @Bean
    public ToolCallbackProvider jdkDocsToolCallbackProvider(JdkDocsMcpTools jdkDocsMcpTools) {
        return MethodToolCallbackProvider.builder()
                .toolObjects(jdkDocsMcpTools)
                .build();
    }
}
