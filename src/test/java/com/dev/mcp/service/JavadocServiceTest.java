package com.dev.mcp.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Testes unitários do {@link JavadocService} e, indiretamente, do {@link JavadocParser}.
 *
 * <p>Não sobem o Spring: instanciam o serviço manualmente, apontando para um Javadoc
 * "falso" em {@code src/test/resources/mock-javadoc/api}. Esse diretório imita fielmente a
 * estrutura HTML do Javadoc real do JDK 25, mas com apenas 4 tipos:</p>
 * <ul>
 *   <li>{@code java.lang.ScopedValue} (com página de detalhes completa);</li>
 *   <li>{@code java.lang.StableValue} (somente no índice);</li>
 *   <li>{@code java.util.stream.Gatherers} (com página de detalhes);</li>
 *   <li>{@code java.net.http.HttpClient} (somente no índice, em outro módulo).</li>
 * </ul>
 * <p>Assim os testes rodam em milissegundos e sem depender do ZIP oficial de ~57 MB.</p>
 */
class JavadocServiceTest {

    /** Caminho absoluto do Javadoc de teste. */
    private static final String MOCK_API_PATH = Path.of("src/test/resources/mock-javadoc/api").toAbsolutePath().toString();

    private JavadocService service;

    /** Antes de cada teste: cria o serviço (limite de 15.000 caracteres) e monta o índice. */
    @BeforeEach
    void setUp() {
        service = new JavadocService(new JavadocParser(), MOCK_API_PATH, 15000, 30, 100);
        service.initializeIndex();
    }

    /** O índice deve conter exatamente os 4 tipos listados no {@code allclasses-index.html} de teste. */
    @Test
    void shouldIndexAllMockClasses() {
        assertThat(service.getIndexedClassCount()).isEqualTo(4);
    }

    /**
     * A busca deve encontrar o tipo, com módulo e "kind" corretos, e o nome
     * sem genéricos (o link no índice é {@code ScopedValue<T>}).
     */
    @Test
    void shouldSearchClassesRankedByRelevance() {
        List<JavadocIndexEntry> results = service.searchClasses("ScopedValue");
        assertThat(results).hasSize(1);
        assertThat(results.getFirst().fqcn()).isEqualTo("java.lang.ScopedValue");
        assertThat(results.getFirst().moduleName()).isEqualTo("java.base");
        assertThat(results.getFirst().kind()).isEqualTo("class");
    }

    /**
     * Sem filtro, o Markdown deve conter: título, módulo, assinatura em bloco Java,
     * exemplo de código (vindo de {@code <pre><code>}) e todos os métodos.
     */
    @Test
    void shouldExtractFullClassDetailsAsMarkdown() {
        String markdown = service.getClassDetails("java.lang.ScopedValue", null);

        assertThat(markdown)
                .contains("# Class ScopedValue<T>")
                .contains("**Module:** `java.base`")
                .contains("```java\npublic final class ScopedValue<T> extends Object\n```")
                .contains("ScopedValue.where(USER, \"alice\")")
                .contains("### `newInstance`")
                .contains("### `where`")
                .contains("### `get`");
    }

    /** Com {@code methodName="where"}, somente o método {@code where} deve aparecer. */
    @Test
    void shouldFilterByMethodName() {
        String markdown = service.getClassDetails("java.lang.ScopedValue", "where");

        assertThat(markdown)
                .contains("### `where`")
                .contains("Creates a new `Carrier`")
                .doesNotContain("### `newInstance`")
                .doesNotContain("### `get`");
    }

    /**
     * Com um limite artificialmente pequeno (250 caracteres), a resposta deve ser truncada
     * e conter a dica para usar {@code methodName}.
     */
    @Test
    void shouldTruncateLargeOutputSmartly() {
        JavadocService smallLimitService = new JavadocService(new JavadocParser(), MOCK_API_PATH, 250, 30, 100);
        smallLimitService.initializeIndex();

        String markdown = smallLimitService.getClassDetails("java.lang.ScopedValue", null);

        assertThat(markdown).contains("Output truncated at 250 characters");
        assertThat(markdown).contains("methodName");
    }

    /** Um nome incompleto ("Scoped") não resolve diretamente, mas deve gerar sugestões. */
    @Test
    void shouldSuggestMatchesWhenClassNotFound() {
        String response = service.getClassDetails("Scoped", null);

        assertThat(response)
                .contains("not found")
                .contains("java.lang.ScopedValue");
    }

    /** Pacotes devem ser agrupados por módulo, em ordem alfabética, e o filtro deve funcionar. */
    @Test
    void shouldListPackagesGroupedByModule() {
        Map<String, Set<String>> all = service.listPackagesByModule(null);
        assertThat(all).containsKeys("java.base", "java.net.http");
        assertThat(all.get("java.base")).containsExactly("java.lang", "java.util.stream");

        Map<String, Set<String>> filtered = service.listPackagesByModule("java.net.http");
        assertThat(filtered).containsOnlyKeys("java.net.http");
    }
}
