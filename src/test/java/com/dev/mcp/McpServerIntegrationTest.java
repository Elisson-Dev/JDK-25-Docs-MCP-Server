package com.dev.mcp;

import com.dev.mcp.mcp.JdkDocsMcpTools;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Teste de integração: sobe o contexto Spring completo (Tomcat em porta aleatória,
 * auto-configuração do Spring AI MCP Server, serviços e tools).
 *
 * <p>A propriedade {@code jdk.docs.path} é sobrescrita para usar o Javadoc de teste,
 * de modo que o contexto suba sem o ZIP oficial do JDK 25.</p>
 *
 * <p>Valida dois aspectos:</p>
 * <ol>
 *   <li>que as 3 tools foram registradas no MCP Server com os nomes esperados pelo cliente;</li>
 *   <li>que as tools funcionam de ponta a ponta (tool → serviço → parser → HTML).</li>
 * </ol>
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "jdk.docs.path=src/test/resources/mock-javadoc/api"
        }
)
class McpServerIntegrationTest {

    /** Bean definido em {@link com.dev.mcp.mcp.McpServerConfig}. */
    @Autowired
    private ToolCallbackProvider toolCallbackProvider;

    @Autowired
    private JdkDocsMcpTools mcpTools;

    /** Os nomes das tools são o "contrato" com o Continue/LLM e não podem mudar sem querer. */
    @Test
    void shouldRegisterAllMcpTools() {
        List<String> toolNames = Arrays.stream(toolCallbackProvider.getToolCallbacks())
                .map(cb -> cb.getToolDefinition().name())
                .toList();

        assertThat(toolNames).containsExactlyInAnyOrder(
                "search_jdk25_classes",
                "get_jdk25_class_details",
                "list_jdk25_packages"
        );
    }

    /** Simula o fluxo típico da LLM: buscar → detalhar (com filtro) → listar pacotes. */
    @Test
    void shouldExecuteSearchAndDetailTools() {
        String searchOutput = mcpTools.searchJdk25Classes("Gatherers");
        assertThat(searchOutput).contains("java.util.stream.Gatherers");

        String detailsOutput = mcpTools.getJdk25ClassDetails("java.util.stream.Gatherers", "windowFixed");
        assertThat(detailsOutput)
                .contains("windowFixed")
                .contains("windows of a fixed size");

        String packagesOutput = mcpTools.listJdk25Packages("java.base");
        assertThat(packagesOutput)
                .contains("java.lang")
                .contains("java.util.stream");
    }
}
