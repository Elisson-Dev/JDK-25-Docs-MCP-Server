package com.dev.mcp.mcp;

import com.dev.mcp.service.JavadocIndexEntry;
import com.dev.mcp.service.JavadocService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Camada de protocolo: expõe as consultas ao Javadoc do JDK 25 como <b>Tools MCP</b>.
 *
 * <p>No Model Context Protocol, <i>tools</i> são funções que a LLM decide chamar de forma
 * autônoma. A LLM só "enxerga" o {@code name}, a {@code description} da tool e as
 * descrições dos parâmetros; por isso esses textos estão em inglês e são bem explicativos
 * — eles funcionam como o "prompt" que ensina o modelo a usar cada ferramenta.</p>
 *
 * <h2>Estratégia "buscar e depois detalhar"</h2>
 * <ol>
 *   <li>{@code search_jdk25_classes}: retorna uma lista curta de nomes (FQCN) e resumos.
 *       É barata em tokens e serve para a LLM descobrir o nome exato da classe.</li>
 *   <li>{@code get_jdk25_class_details}: retorna a documentação completa de
 *       <b>uma</b> classe, opcionalmente filtrada por método.</li>
 *   <li>{@code list_jdk25_packages}: navegação por módulos e pacotes (evolução sugerida
 *       na seção 5 do plano).</li>
 * </ol>
 * <p>Se a busca devolvesse o conteúdo completo de várias classes de uma só vez, a resposta
 * ficaria enorme, lenta e estouraria a janela de contexto do modelo.</p>
 *
 * <p>Esta classe é deliberadamente "fina": ela apenas registra log, delega ao
 * {@link JavadocService} e formata o resultado em Markdown.</p>
 */
@Component
public class JdkDocsMcpTools {

    private static final Logger log = LoggerFactory.getLogger(JdkDocsMcpTools.class);

    /** Serviço de domínio que conhece o índice e o parser do Javadoc. */
    private final JavadocService javadocService;

    /**
     * Injeção de dependência via construtor (preferível a {@code @Autowired} em campo,
     * pois deixa o campo {@code final} e facilita testes).
     */
    public JdkDocsMcpTools(JavadocService javadocService) {
        this.javadocService = javadocService;
    }

    /**
     * Tool MCP {@code search_jdk25_classes}.
     *
     * <p>Passo-a-passo:</p>
     * <ol>
     *   <li>Registra a chamada no log (visível com {@code docker logs -f jdk25-mcp}).</li>
     *   <li>Pede ao serviço os tipos que contêm o termo, já ordenados por relevância.</li>
     *   <li>Se não houver resultado, informa quantos tipos estão indexados — isso ajuda a
     *       diagnosticar índice vazio (ex.: Javadoc não extraído no contêiner).</li>
     *   <li>Caso contrário, monta uma lista Markdown: FQCN, tipo, módulo e resumo.</li>
     * </ol>
     *
     * @param query termo de busca (nome parcial, pacote ou palavra-chave do resumo)
     * @return lista Markdown com os tipos encontrados
     */
    @Tool(
            name = "search_jdk25_classes",
            description = "Search for JDK 25 classes, interfaces, records, enums, or annotations by name, package, or keyword. "
                    + "Use this first to discover the exact fully qualified class name (FQCN) before calling get_jdk25_class_details."
    )
    public String searchJdk25Classes(
            @ToolParam(description = "Search term such as a class name, partial name, or keyword (e.g. 'ScopedValue', 'Gatherers', 'StableValue', 'VirtualThread')")
            String query
    ) {
        log.info("MCP tool invoked: search_jdk25_classes(query='{}')", query);

        // Passo 1: consulta o índice em memória (resultado limitado por jdk.docs.max-search-results).
        List<JavadocIndexEntry> results = javadocService.searchClasses(query);

        // Passo 2: resposta amigável quando nada é encontrado.
        if (results.isEmpty()) {
            return "No JDK 25 classes found matching `" + query + "` (indexed types: "
                    + javadocService.getIndexedClassCount() + ").";
        }

        // Passo 3: formata cada resultado como um item de lista Markdown.
        StringBuilder sb = new StringBuilder();
        sb.append("Found ").append(results.size()).append(" JDK 25 type(s) matching `").append(query).append("`:\n\n");
        for (JavadocIndexEntry entry : results) {
            sb.append("- **`").append(entry.fqcn()).append("`** (").append(entry.kind());
            if (!entry.moduleName().isEmpty()) {
                sb.append(", module `").append(entry.moduleName()).append("`");
            }
            sb.append(")");
            if (!entry.summary().isEmpty()) {
                sb.append(" — ").append(entry.summary());
            }
            sb.append("\n");
        }
        return sb.toString().trim();
    }

    /**
     * Tool MCP {@code get_jdk25_class_details}.
     *
     * <p>Toda a lógica (resolução do nome, cache, parsing e truncamento) fica no
     * {@link JavadocService#getClassDetails(String, String)}; aqui apenas registramos e delegamos.</p>
     *
     * @param fullyQualifiedClassName nome totalmente qualificado (ou nome simples, se não for ambíguo)
     * @param methodName              filtro opcional por método/construtor/campo; {@code required = false}
     *                                faz o parâmetro aparecer como opcional no JSON Schema da tool
     * @return documentação da classe em Markdown
     */
    @Tool(
            name = "get_jdk25_class_details",
            description = "Retrieve the official JDK 25 Javadoc documentation for a specific class, interface, record, or enum formatted as Markdown, "
                    + "including class signature, description, constructors, and methods. Optionally filter to a single method for large classes."
    )
    public String getJdk25ClassDetails(
            @ToolParam(description = "Fully qualified class name (e.g. 'java.lang.ScopedValue', 'java.util.stream.Gatherers')")
            String fullyQualifiedClassName,
            @ToolParam(required = false, description = "Optional method or constructor name to filter the output (recommended for large classes like 'java.lang.String')")
            String methodName
    ) {
        log.info("MCP tool invoked: get_jdk25_class_details(fqcn='{}', methodName='{}')",
                fullyQualifiedClassName, methodName);
        return javadocService.getClassDetails(fullyQualifiedClassName, methodName);
    }

    /**
     * Tool MCP {@code list_jdk25_packages}.
     *
     * <p>Passo-a-passo:</p>
     * <ol>
     *   <li>Obtém do serviço um mapa ordenado {@code módulo → conjunto ordenado de pacotes}.</li>
     *   <li>Se vazio, devolve mensagem explicando (com o filtro usado, se houver).</li>
     *   <li>Caso contrário, gera um título Markdown por módulo seguido da lista de pacotes.</li>
     * </ol>
     *
     * @param moduleName filtro opcional (substring) pelo nome do módulo, ex.: {@code java.base}
     * @return pacotes agrupados por módulo, em Markdown
     */
    @Tool(
            name = "list_jdk25_packages",
            description = "List indexed JDK 25 packages grouped by module. Optionally filter by a module name (e.g. 'java.base', 'java.net.http')."
    )
    public String listJdk25Packages(
            @ToolParam(required = false, description = "Optional module name or substring filter (e.g. 'java.base', 'java.net.http')")
            String moduleName
    ) {
        log.info("MCP tool invoked: list_jdk25_packages(moduleName='{}')", moduleName);
        Map<String, Set<String>> grouped = javadocService.listPackagesByModule(moduleName);

        if (grouped.isEmpty()) {
            return "No JDK 25 packages found"
                    + (moduleName != null && !moduleName.isBlank() ? " for module `" + moduleName + "`" : "")
                    + ".";
        }

        StringBuilder sb = new StringBuilder();
        for (var entry : grouped.entrySet()) {
            sb.append("### Module `").append(entry.getKey()).append("` (")
                    .append(entry.getValue().size()).append(" packages)\n");
            for (String pkg : entry.getValue()) {
                sb.append("- `").append(pkg).append("`\n");
            }
            sb.append("\n");
        }
        return sb.toString().trim();
    }
}
