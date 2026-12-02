package com.dev.mcp.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Serviço de domínio responsável por <b>indexar</b> o Javadoc do JDK 25 e <b>responder consultas</b>.
 *
 * <h2>Ciclo de vida</h2>
 * <ol>
 *   <li><b>Construção:</b> o Spring injeta o {@link JavadocParser} e as propriedades
 *       {@code jdk.docs.*} do {@code application.properties} (com valores padrão caso ausentes).
 *       Também é criado o cache LRU (Caffeine).</li>
 *   <li><b>Inicialização ({@code @PostConstruct}):</b> lê {@code allclasses-index.html} uma única
 *       vez e preenche um {@link ConcurrentHashMap} {@code FQCN → JavadocIndexEntry}.
 *       Aproximadamente 5.000 tipos do JDK ficam em memória, ocupando poucos MB.</li>
 *   <li><b>Consultas:</b> buscas são feitas sobre o mapa em memória (sem I/O). Apenas o
 *       detalhamento de uma classe lê o arquivo {@code .html} correspondente — e o resultado
 *       em Markdown é guardado em cache para chamadas futuras.</li>
 * </ol>
 *
 * <h2>Concorrência</h2>
 * <p>Com Virtual Threads, várias requisições podem chegar ao mesmo tempo. Por isso o índice é
 * um {@code ConcurrentHashMap} e o cache Caffeine é thread-safe; o método
 * {@code cache.get(chave, função)} garante que a mesma classe não seja parseada duas vezes em
 * paralelo.</p>
 */
@Service
public class JavadocService {

    private static final Logger log = LoggerFactory.getLogger(JavadocService.class);

    /** Componente que entende o HTML do Javadoc e gera Markdown. */
    private final JavadocParser parser;

    /** Diretório raiz da API do Javadoc (onde fica {@code allclasses-index.html}). */
    private final Path docsApiPath;

    /** Limite de caracteres de uma resposta de detalhes antes do truncamento inteligente. */
    private final int maxResponseChars;

    /** Quantidade máxima de itens retornados por uma busca. */
    private final int maxSearchResults;

    /** Índice em memória: nome totalmente qualificado → metadados do tipo. */
    private final ConcurrentHashMap<String, JavadocIndexEntry> classIndex = new ConcurrentHashMap<>();

    /**
     * Cache LRU do Markdown já gerado. A chave é {@code "<fqcn>#<método em minúsculas>"},
     * de modo que "classe inteira" e "classe filtrada por método" são entradas distintas.
     */
    private final Cache<String, String> markdownCache;

    /**
     * Construtor com injeção das dependências e configurações.
     *
     * <p>A sintaxe {@code ${propriedade:valorPadrao}} do {@code @Value} permite que a aplicação
     * suba mesmo sem a propriedade definida. Os testes usam este construtor diretamente,
     * sem Spring, passando um diretório de Javadoc "falso".</p>
     *
     * @param parser           parser HTML → Markdown
     * @param docsPath         caminho do diretório {@code docs/api} extraído
     * @param maxResponseChars limite de caracteres das respostas de detalhes
     * @param maxSearchResults limite de itens por busca
     * @param cacheMaxSize     número máximo de entradas no cache LRU
     */
    public JavadocService(
            JavadocParser parser,
            @Value("${jdk.docs.path:/app/javadoc/docs/api}") String docsPath,
            @Value("${jdk.docs.max-response-chars:15000}") int maxResponseChars,
            @Value("${jdk.docs.max-search-results:30}") int maxSearchResults,
            @Value("${jdk.docs.cache-max-size:500}") int cacheMaxSize
    ) {
        this.parser = parser;
        this.docsApiPath = Path.of(docsPath);
        this.maxResponseChars = maxResponseChars;
        this.maxSearchResults = maxSearchResults;
        // Caffeine usa o algoritmo W-TinyLFU: quando o limite é atingido, descarta as
        // entradas menos úteis (comportamento semelhante a um LRU, porém mais eficiente).
        this.markdownCache = Caffeine.newBuilder()
                .maximumSize(cacheMaxSize)
                .build();
    }

    /**
     * Monta o índice em memória na inicialização da aplicação.
     *
     * <p>Passo-a-passo:</p>
     * <ol>
     *   <li>Verifica se o diretório do Javadoc existe. Se não existir, apenas registra um
     *       aviso — o servidor sobe mesmo assim (com índice vazio) em vez de falhar.</li>
     *   <li>Pede ao parser a lista de todos os tipos de {@code allclasses-index.html}.</li>
     *   <li>Insere cada tipo no mapa usando o FQCN como chave.</li>
     *   <li>Registra no log quantos tipos foram indexados e o tempo gasto — é a mensagem
     *       de validação citada no Passo 7 do plano.</li>
     * </ol>
     */
    @PostConstruct
    public void initializeIndex() {
        // Passo 1: diretório ausente não derruba a aplicação.
        if (!Files.isDirectory(docsApiPath)) {
            log.warn("JDK 25 Javadoc directory not found at '{}'. Server started with an empty index.", docsApiPath);
            return;
        }

        long startNanos = System.nanoTime();
        try {
            // Passo 2: parsing do índice global do Javadoc.
            List<JavadocIndexEntry> entries = parser.parseAllClassesIndex(docsApiPath);

            // Passo 3: (re)popula o mapa.
            classIndex.clear();
            for (JavadocIndexEntry entry : entries) {
                classIndex.put(entry.fqcn(), entry);
            }

            // Passo 4: log de validação.
            long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;
            log.info("Indexed {} JDK 25 types from '{}' in {} ms.", classIndex.size(), docsApiPath, elapsedMs);
        } catch (IOException e) {
            log.error("Failed to index JDK 25 Javadoc from '{}'", docsApiPath, e);
        }
    }

    /**
     * @return quantidade de tipos atualmente indexados (útil para diagnóstico)
     */
    public int getIndexedClassCount() {
        return classIndex.size();
    }

    /**
     * Busca tipos no índice pelo nome simples, FQCN ou texto do resumo.
     *
     * <p>Passo-a-passo:</p>
     * <ol>
     *   <li>Normaliza a consulta (trim + minúsculas com {@link Locale#ROOT}, evitando
     *       problemas de localidade como o "i" turco).</li>
     *   <li>Filtra os tipos que contêm o termo ({@link #matches}).</li>
     *   <li>Ordena por relevância ({@link #matchScore}) e, em caso de empate, alfabeticamente
     *       pelo FQCN — garantindo resultados determinísticos.</li>
     *   <li>Limita a quantidade de itens para economizar tokens da LLM.</li>
     * </ol>
     *
     * @param query termo de busca
     * @return lista ordenada (possivelmente vazia) de tipos encontrados
     */
    public List<JavadocIndexEntry> searchClasses(String query) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        String q = query.trim().toLowerCase(Locale.ROOT);

        return classIndex.values().stream()
                .filter(e -> matches(e, q))
                .sorted(Comparator
                        .comparingInt((JavadocIndexEntry e) -> matchScore(e, q))
                        .thenComparing(JavadocIndexEntry::fqcn))
                .limit(maxSearchResults)
                .toList();
    }

    /**
     * Retorna a documentação em Markdown de uma classe.
     *
     * <p>Passo-a-passo:</p>
     * <ol>
     *   <li>Valida a entrada.</li>
     *   <li>Resolve o nome informado para uma entrada do índice ({@link #resolveEntry}),
     *       aceitando FQCN exato, FQCN sem diferenciar maiúsculas ou nome simples não ambíguo.</li>
     *   <li>Se não encontrar, faz uma busca aproximada e devolve sugestões ("Did you mean...?"),
     *       permitindo que a LLM corrija o nome na próxima chamada.</li>
     *   <li>Monta a chave de cache e, se o Markdown não estiver em cache, lê o HTML e o converte
     *       via {@link JavadocParser#parseClassDetails}. Erros de I/O viram mensagens de texto,
     *       pois uma tool MCP deve sempre responder algo útil ao modelo.</li>
     * </ol>
     *
     * @param fullyQualifiedClassName nome da classe
     * @param methodName              filtro opcional por membro
     * @return Markdown com a documentação, sugestões ou mensagem de erro
     */
    public String getClassDetails(String fullyQualifiedClassName, String methodName) {
        // Passo 1: validação.
        if (fullyQualifiedClassName == null || fullyQualifiedClassName.isBlank()) {
            return "Error: `fullyQualifiedClassName` must not be empty.";
        }

        // Passo 2: resolução do nome.
        String requested = fullyQualifiedClassName.trim();
        Optional<JavadocIndexEntry> resolved = resolveEntry(requested);

        // Passo 3: não encontrado → sugestões.
        if (resolved.isEmpty()) {
            List<JavadocIndexEntry> suggestions = searchClasses(requested);
            if (!suggestions.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                sb.append("Class `").append(requested).append("` not found. Did you mean one of these?\n");
                suggestions.stream().limit(10).forEach(s ->
                        sb.append("- `").append(s.fqcn()).append("` (").append(s.kind()).append(")\n"));
                return sb.toString();
            }
            return "Class `" + requested + "` was not found in the JDK 25 Javadoc index ("
                    + classIndex.size() + " types indexed).";
        }

        // Passo 4: cache + parsing sob demanda.
        JavadocIndexEntry entry = resolved.get();
        String normalizedMethod = methodName == null ? "" : methodName.trim();
        String cacheKey = entry.fqcn() + "#" + normalizedMethod.toLowerCase(Locale.ROOT);

        // O "_" é uma variável sem nome (unnamed variable, Java 22+): a chave não é usada no lambda.
        return markdownCache.get(cacheKey, _ -> {
            try {
                if (!Files.isRegularFile(entry.htmlFile())) {
                    return "Javadoc HTML file not found for `" + entry.fqcn() + "` at `" + entry.htmlFile() + "`.";
                }
                return parser.parseClassDetails(entry, normalizedMethod, maxResponseChars);
            } catch (IOException e) {
                log.error("Failed to parse Javadoc for {}", entry.fqcn(), e);
                return "Error reading Javadoc for `" + entry.fqcn() + "`: " + e.getMessage();
            }
        });
    }

    /**
     * Agrupa os pacotes indexados por módulo.
     *
     * <p>Usa {@link TreeMap} e {@link TreeSet} para que módulos e pacotes saiam em ordem
     * alfabética, gerando uma saída estável e fácil de ler.</p>
     *
     * @param moduleFilter filtro opcional (substring, sem diferenciar maiúsculas) pelo nome do módulo
     * @return mapa ordenado {@code módulo → pacotes}
     */
    public Map<String, Set<String>> listPackagesByModule(String moduleFilter) {
        String filter = moduleFilter == null ? "" : moduleFilter.trim().toLowerCase(Locale.ROOT);
        Map<String, Set<String>> grouped = new TreeMap<>();

        for (JavadocIndexEntry entry : classIndex.values()) {
            String mod = entry.moduleName().isEmpty() ? "(unnamed)" : entry.moduleName();
            if (!filter.isEmpty() && !mod.toLowerCase(Locale.ROOT).contains(filter)) {
                continue;
            }
            if (!entry.packageName().isEmpty()) {
                grouped.computeIfAbsent(mod, _ -> new TreeSet<>()).add(entry.packageName());
            }
        }
        return grouped;
    }

    /**
     * Resolve um nome informado pelo usuário/LLM para uma entrada do índice, em três tentativas:
     * <ol>
     *   <li>FQCN exato (busca O(1) no mapa);</li>
     *   <li>FQCN ignorando maiúsculas/minúsculas;</li>
     *   <li>nome simples, desde que exista <b>apenas um</b> tipo com esse nome
     *       (ex.: {@code "ScopedValue"} é único, mas {@code "List"} existe em
     *       {@code java.util} e {@code java.awt}, então seria ambíguo).</li>
     * </ol>
     */
    private Optional<JavadocIndexEntry> resolveEntry(String name) {
        // Tentativa 1: FQCN exato.
        JavadocIndexEntry exact = classIndex.get(name);
        if (exact != null) {
            return Optional.of(exact);
        }

        // Tentativa 2: FQCN sem diferenciar maiúsculas.
        Optional<JavadocIndexEntry> caseInsensitive = classIndex.values().stream()
                .filter(e -> e.fqcn().equalsIgnoreCase(name))
                .findFirst();
        if (caseInsensitive.isPresent()) {
            return caseInsensitive;
        }

        // Tentativa 3: nome simples não ambíguo.
        List<JavadocIndexEntry> simpleMatches = classIndex.values().stream()
                .filter(e -> e.simpleName().equalsIgnoreCase(name))
                .toList();
        if (simpleMatches.size() == 1) {
            return Optional.of(simpleMatches.getFirst()); // getFirst(): Sequenced Collections (Java 21+)
        }

        return Optional.empty();
    }

    /** Um tipo "casa" com a consulta se o termo aparece no nome simples, no FQCN ou no resumo. */
    private boolean matches(JavadocIndexEntry e, String q) {
        return e.simpleName().toLowerCase(Locale.ROOT).contains(q)
                || e.fqcn().toLowerCase(Locale.ROOT).contains(q)
                || e.summary().toLowerCase(Locale.ROOT).contains(q);
    }

    /**
     * Pontuação de relevância (quanto <b>menor</b>, mais relevante):
     * <ul>
     *   <li>0 — nome simples ou FQCN idêntico à consulta;</li>
     *   <li>1 — nome simples começa com a consulta;</li>
     *   <li>2 — nome simples contém a consulta;</li>
     *   <li>3 — apenas o FQCN (pacote) contém a consulta;</li>
     *   <li>4 — apenas o resumo contém a consulta.</li>
     * </ul>
     */
    private int matchScore(JavadocIndexEntry e, String q) {
        String simple = e.simpleName().toLowerCase(Locale.ROOT);
        String fqcn = e.fqcn().toLowerCase(Locale.ROOT);
        if (simple.equals(q) || fqcn.equals(q)) {
            return 0;
        }
        if (simple.startsWith(q)) {
            return 1;
        }
        if (simple.contains(q)) {
            return 2;
        }
        if (fqcn.contains(q)) {
            return 3;
        }
        return 4;
    }
}
