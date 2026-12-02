package com.dev.mcp.service;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.jsoup.select.Elements;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lê as páginas HTML do Javadoc do JDK 25 com o <b>Jsoup</b> e as converte em <b>Markdown</b>
 * limpo e econômico em tokens, adequado para ser enviado a uma LLM.
 *
 * <h2>Por que converter para Markdown?</h2>
 * <p>O HTML gerado pelo {@code javadoc} contém muito "boilerplate": menus de navegação,
 * scripts, CSS, barras de busca e tabelas de resumo. Enviar o HTML bruto ao Continue
 * desperdiçaria a janela de contexto do modelo. Este parser extrai apenas o que importa:</p>
 * <ul>
 *   <li>o título e a assinatura do tipo ({@code div.type-signature});</li>
 *   <li>a descrição principal ({@code section.class-description > div.block});</li>
 *   <li>as notas ({@code dl.notes}: Since, Parameters, Returns, Throws...);</li>
 *   <li>os detalhes de construtores, métodos, constantes de enum e campos
 *       ({@code section.*-details section.detail}).</li>
 * </ul>
 *
 * <h2>Estrutura HTML do Javadoc (JDK 17+) usada como referência</h2>
 * <pre>{@code
 * <h1 class="title">Class ScopedValue<T></h1>
 * <section class="class-description">
 *   <div class="type-signature">public final class ScopedValue<T> ...</div>
 *   <div class="block">Descrição...</div>
 *   <dl class="notes"><dt>Since:</dt><dd>25</dd></dl>
 * </section>
 * <section class="method-details">
 *   <section class="detail" id="get()">
 *     <h3>get</h3>
 *     <div class="member-signature">public T get()</div>
 *     <div class="block">Descrição do método...</div>
 *     <dl class="notes">...</dl>
 *   </section>
 * </section>
 * }</pre>
 *
 * <p>A classe não guarda estado mutável, portanto é thread-safe e pode ser um singleton Spring.</p>
 */
@Component
public class JavadocParser {

    /**
     * Expressão regular para o atributo {@code title} dos links do índice.
     * Exemplos: {@code "class in java.lang"}, {@code "interface in java.util.stream"},
     * {@code "enum class in java.time"}.
     * <ul>
     *   <li>Grupo 1 → tipo da declaração ({@code class}, {@code interface}, {@code enum class}...);</li>
     *   <li>Grupo 2 → nome do pacote.</li>
     * </ul>
     */
    private static final Pattern TITLE_PATTERN = Pattern.compile("^(.+?)\\s+in\\s+([\\w.]+)$");

    // =====================================================================================
    // 1) PARSING DO ÍNDICE GLOBAL (allclasses-index.html)
    // =====================================================================================

    /**
     * Lê o arquivo {@code allclasses-index.html} e devolve uma entrada para cada tipo do JDK.
     *
     * <p>Trecho real do arquivo do JDK 25:</p>
     * <pre>{@code
     * <div class="col-first ..."><a href="java.base/java/lang/ScopedValue.html"
     *      title="class in java.lang">ScopedValue<T></a></div>
     * <div class="col-last ..."><div class="block">A value that may be safely...</div></div>
     * }</pre>
     *
     * <p>Passo-a-passo:</p>
     * <ol>
     *   <li>Localiza o arquivo; se não existir, retorna lista vazia.</li>
     *   <li>Seleciona, via seletor CSS, todos os links da primeira coluna da tabela.</li>
     *   <li>Para cada link: valida o {@code href} e impede <i>path traversal</i>
     *       (o caminho resolvido precisa continuar dentro de {@code apiRoot}).</li>
     *   <li>Remove os genéricos do nome ({@code ScopedValue<T>} → {@code ScopedValue}).</li>
     *   <li>Extrai tipo e pacote do atributo {@code title}; se falhar, infere o pacote pelo caminho.</li>
     *   <li>Infere o módulo pelo prefixo do caminho ({@code java.base/...}).</li>
     *   <li>Lê o resumo na célula vizinha ({@code div.col-last}).</li>
     * </ol>
     *
     * @param apiRoot diretório {@code docs/api} do Javadoc extraído
     * @return lista de tipos encontrados
     * @throws IOException se o arquivo não puder ser lido
     */
    public List<JavadocIndexEntry> parseAllClassesIndex(Path apiRoot) throws IOException {
        // Passo 1: localizar o índice.
        Path indexFile = apiRoot.resolve("allclasses-index.html");
        if (!Files.isRegularFile(indexFile)) {
            return List.of();
        }

        // Passo 2: carregar o HTML e selecionar os links de classes.
        Document doc = Jsoup.parse(indexFile.toFile(), StandardCharsets.UTF_8.name());
        Elements classLinks = doc.select("div.summary-table div.col-first a[href]");
        List<JavadocIndexEntry> entries = new ArrayList<>(classLinks.size());

        for (Element link : classLinks) {
            // Passo 3: validar o href e proteger contra path traversal (ex.: "../../etc/passwd").
            String href = link.attr("href").trim();
            if (href.isEmpty() || !href.endsWith(".html")) {
                continue;
            }

            Path htmlFile = apiRoot.resolve(href).normalize();
            if (!htmlFile.startsWith(apiRoot.normalize())) {
                continue;
            }

            // Passo 4: no JDK 25 o texto do link inclui os genéricos ("ScopedValue<T>"); removemos.
            String rawName = link.text().trim();
            int genericIdx = rawName.indexOf('<');
            String simpleName = genericIdx > 0 ? rawName.substring(0, genericIdx).trim() : rawName;

            // Passo 5: tipo e pacote a partir do atributo title ("class in java.lang").
            String title = link.attr("title").trim();
            String kind = "type";
            String packageName = "";

            Matcher matcher = TITLE_PATTERN.matcher(title);
            if (matcher.matches()) {
                kind = matcher.group(1).trim();
                packageName = matcher.group(2).trim();
            } else {
                packageName = inferPackageFromHref(href);
            }

            // Passo 6: módulo e nome totalmente qualificado.
            String moduleName = inferModuleFromHref(href, packageName);
            String fqcn = packageName.isEmpty() ? simpleName : packageName + "." + simpleName;

            // Passo 7: resumo na coluna da direita.
            String summary = "";
            Element colFirst = link.closest("div.col-first");
            if (colFirst != null) {
                Element colLast = colFirst.nextElementSibling();
                if (colLast != null && colLast.hasClass("col-last")) {
                    summary = normalizeWhitespace(colLast.text());
                }
            }

            entries.add(new JavadocIndexEntry(fqcn, simpleName, packageName, moduleName, kind, summary, htmlFile));
        }

        return entries;
    }

    // =====================================================================================
    // 2) PARSING DA PÁGINA DE UMA CLASSE
    // =====================================================================================

    /**
     * Extrai a documentação de uma classe do seu arquivo HTML e a formata em Markdown.
     *
     * <p>Passo-a-passo:</p>
     * <ol>
     *   <li>Gera o cabeçalho: título {@code h1}, módulo, pacote e FQCN.</li>
     *   <li>Gera o bloco de código com a assinatura do tipo.</li>
     *   <li>Se <b>não</b> houver filtro de método, inclui a descrição completa e as notas da classe
     *       (com filtro, isso é omitido para economizar tokens).</li>
     *   <li>Adiciona as seções de Construtores, Métodos, Constantes de Enum e Campos — todas
     *       respeitando o filtro, se houver.</li>
     *   <li>Se havia filtro e nenhum membro casou, informa isso explicitamente.</li>
     *   <li>Aplica o truncamento inteligente.</li>
     * </ol>
     *
     * @param entry            entrada do índice correspondente à classe
     * @param methodNameFilter filtro opcional por nome de membro ({@code null} ou vazio = sem filtro)
     * @param maxChars         tamanho máximo da resposta antes do truncamento
     * @return documentação em Markdown
     * @throws IOException se o arquivo HTML não puder ser lido
     */
    public String parseClassDetails(JavadocIndexEntry entry, String methodNameFilter, int maxChars) throws IOException {
        Document doc = Jsoup.parse(entry.htmlFile().toFile(), StandardCharsets.UTF_8.name());
        StringBuilder md = new StringBuilder(4096);

        // Passo 1: cabeçalho e metadados.
        Element titleEl = doc.selectFirst("h1.title");
        String heading = titleEl != null ? normalizeWhitespace(titleEl.text()) : entry.fqcn();
        md.append("# ").append(heading).append("\n\n");

        if (!entry.moduleName().isEmpty()) {
            md.append("- **Module:** `").append(entry.moduleName()).append("`\n");
        }
        if (!entry.packageName().isEmpty()) {
            md.append("- **Package:** `").append(entry.packageName()).append("`\n");
        }
        md.append("- **FQCN:** `").append(entry.fqcn()).append("`\n\n");

        // Passos 2 e 3: assinatura, descrição e notas da classe.
        Element classDescSection = doc.selectFirst("section.class-description");
        if (classDescSection != null) {
            Element typeSig = classDescSection.selectFirst("div.type-signature");
            if (typeSig != null) {
                md.append("```java\n").append(cleanSignature(typeSig.text())).append("\n```\n\n");
            }

            boolean hasMethodFilter = methodNameFilter != null && !methodNameFilter.isBlank();
            if (!hasMethodFilter) {
                // "> div.block" = apenas o filho direto, evitando pegar blocos de membros aninhados.
                Element descBlock = classDescSection.selectFirst("> div.block");
                if (descBlock != null) {
                    md.append("## Description\n\n");
                    md.append(htmlBlockToMarkdown(descBlock)).append("\n\n");
                }
                appendNotes(md, classDescSection.selectFirst("> dl.notes"));
            }
        }

        String filter = methodNameFilter == null ? "" : methodNameFilter.trim();

        // Passo 4: membros da classe.
        appendMemberDetails(md, doc, "section.constructor-details section.detail", "Constructors", filter);
        appendMemberDetails(md, doc, "section.method-details section.detail", "Methods", filter);
        appendMemberDetails(md, doc, "section.constant-details section.detail", "Enum Constants", filter);
        appendMemberDetails(md, doc, "section.field-details section.detail", "Fields", filter);

        // Passo 5: filtro sem nenhum resultado.
        if (!filter.isEmpty() && !md.toString().contains("## Constructors")
                && !md.toString().contains("## Methods")
                && !md.toString().contains("## Enum Constants")
                && !md.toString().contains("## Fields")) {
            md.append("_No member matching `").append(filter).append("` was found in `")
                    .append(entry.fqcn()).append("`._\n");
        }

        // Passo 6: truncamento inteligente.
        return truncateSmartly(md.toString().trim(), maxChars, entry.fqcn());
    }

    /**
     * Adiciona ao Markdown uma seção de membros (construtores, métodos, campos...).
     *
     * <p>Passo-a-passo:</p>
     * <ol>
     *   <li>Seleciona todos os blocos {@code section.detail} da seção desejada.</li>
     *   <li>Se houver filtro, mantém apenas os membros cujo nome ({@code h3}) ou {@code id}
     *       (que inclui a assinatura, ex.: {@code where(java.lang.ScopedValue,T)}) contém o termo.</li>
     *   <li>Para cada membro: título {@code ###}, assinatura em bloco de código, descrição e notas.</li>
     * </ol>
     *
     * @param md           buffer de saída
     * @param doc          documento HTML da classe
     * @param selector     seletor CSS dos blocos de detalhe
     * @param sectionTitle título da seção no Markdown
     * @param filter       filtro por nome ({@code ""} = todos)
     */
    private void appendMemberDetails(StringBuilder md, Document doc, String selector, String sectionTitle, String filter) {
        Elements details = doc.select(selector);
        if (details.isEmpty()) {
            return;
        }

        // Passo 2: aplicação do filtro.
        List<Element> matched = new ArrayList<>();
        String lowerFilter = filter.toLowerCase(Locale.ROOT);

        for (Element detail : details) {
            if (lowerFilter.isEmpty()) {
                matched.add(detail);
            } else {
                Element h3 = detail.selectFirst("h3");
                String name = h3 != null ? h3.text().trim() : "";
                String id = detail.attr("id");
                if (name.equalsIgnoreCase(filter)
                        || name.toLowerCase(Locale.ROOT).contains(lowerFilter)
                        || id.toLowerCase(Locale.ROOT).contains(lowerFilter)) {
                    matched.add(detail);
                }
            }
        }

        if (matched.isEmpty()) {
            return;
        }

        // Passo 3: renderização de cada membro.
        md.append("## ").append(sectionTitle).append("\n\n");
        for (Element detail : matched) {
            Element h3 = detail.selectFirst("h3");
            if (h3 != null) {
                md.append("### `").append(normalizeWhitespace(h3.text())).append("`\n\n");
            }

            Element sig = detail.selectFirst("div.member-signature");
            if (sig != null) {
                md.append("```java\n").append(cleanSignature(sig.text())).append("\n```\n\n");
            }

            Element block = detail.selectFirst("div.block");
            if (block != null) {
                md.append(htmlBlockToMarkdown(block)).append("\n\n");
            }

            appendNotes(md, detail.selectFirst("dl.notes"));
        }
    }

    /**
     * Converte uma lista de definições {@code <dl class="notes">} em itens Markdown.
     *
     * <p>No HTML, cada rótulo {@code <dt>} (ex.: "Parameters:") é seguido de um ou mais
     * {@code <dd>} com os valores. Guardamos o último rótulo visto e geramos
     * {@code - **Rótulo:** valor} para cada {@code <dd>}. Listas "See Also" muito longas
     * (mais de 250 caracteres) são descartadas, pois raramente ajudam a LLM.</p>
     *
     * @param md      buffer de saída
     * @param notesDl elemento {@code dl.notes} (pode ser {@code null})
     */
    private void appendNotes(StringBuilder md, Element notesDl) {
        if (notesDl == null) {
            return;
        }
        String currentLabel = null;
        StringBuilder notesBuf = new StringBuilder();

        for (Element child : notesDl.children()) {
            if ("dt".equalsIgnoreCase(child.tagName())) {
                // Remove o ":" final do rótulo ("Since:" → "Since").
                currentLabel = normalizeWhitespace(child.text()).replaceAll(":$", "");
            } else if ("dd".equalsIgnoreCase(child.tagName()) && currentLabel != null) {
                if ("See Also".equalsIgnoreCase(currentLabel) && child.text().length() > 250) {
                    continue;
                }
                notesBuf.append("- **").append(currentLabel).append(":** ")
                        .append(normalizeWhitespace(htmlBlockToMarkdown(child))).append("\n");
            }
        }

        if (!notesBuf.isEmpty()) {
            md.append(notesBuf).append("\n");
        }
    }

    // =====================================================================================
    // 3) CONVERSÃO GENÉRICA HTML → MARKDOWN
    // =====================================================================================

    /**
     * Converte um bloco HTML arbitrário em Markdown e faz a limpeza final:
     * remove espaços antes de quebras de linha e colapsa 3+ quebras consecutivas em 2.
     */
    private String htmlBlockToMarkdown(Element element) {
        StringBuilder out = new StringBuilder();
        renderNode(element, out);
        return out.toString()
                .replaceAll("[ \\t]+\\n", "\n")
                .replaceAll("\\n{3,}", "\n\n")
                .trim();
    }

    /**
     * Percorre recursivamente a árvore DOM e escreve o equivalente em Markdown.
     *
     * <p>Mapeamento aplicado:</p>
     * <table>
     *   <caption>HTML → Markdown</caption>
     *   <tr><th>HTML</th><th>Markdown</th></tr>
     *   <tr><td>{@code <pre>}</td><td>bloco {@code ```java ... ```}</td></tr>
     *   <tr><td>{@code <code>}</td><td>{@code `código`} (exceto dentro de {@code <pre>})</td></tr>
     *   <tr><td>{@code <p>}</td><td>parágrafo separado por linha em branco</td></tr>
     *   <tr><td>{@code <ul>/<ol>/<li>}</td><td>lista com {@code - }</td></tr>
     *   <tr><td>{@code <strong>/<b>}</td><td>{@code **negrito**}</td></tr>
     *   <tr><td>{@code <em>/<i>}</td><td>{@code *itálico*}</td></tr>
     *   <tr><td>{@code <h2>/<h3>/<h4>}</td><td>{@code #### título}</td></tr>
     *   <tr><td>outras tags ({@code <a>}, {@code <span>}...)</td><td>apenas o conteúdo (tag descartada)</td></tr>
     * </table>
     *
     * <p>Utiliza <i>pattern matching</i> para {@code instanceof} e {@code switch} com setas
     * (recursos modernos do Java).</p>
     */
    private void renderNode(Node node, StringBuilder out) {
        // Nó de texto: dentro de <pre> preserva a formatação; fora, colapsa espaços/quebras do HTML.
        if (node instanceof TextNode textNode) {
            String text = textNode.getWholeText();
            if (isInsidePre(node)) {
                out.append(text);
            } else {
                out.append(text.replaceAll("\\s+", " "));
            }
            return;
        }

        // Ignora comentários, DataNodes (<script>/<style>) etc.
        if (!(node instanceof Element el)) {
            return;
        }

        String tag = el.tagName().toLowerCase(Locale.ROOT);
        switch (tag) {
            case "pre" -> {
                // Exemplos de código do Javadoc viram blocos Java no Markdown.
                String code = el.text().stripTrailing();
                out.append("\n\n```java\n").append(code).append("\n```\n\n");
            }
            case "code" -> {
                if (isInsidePre(el)) {
                    out.append(el.text());
                } else {
                    out.append("`").append(normalizeWhitespace(el.text())).append("`");
                }
            }
            case "p" -> {
                out.append("\n\n");
                for (Node child : el.childNodes()) {
                    renderNode(child, out);
                }
                out.append("\n\n");
            }
            case "br" -> out.append("\n");
            case "li" -> {
                out.append("\n- ");
                for (Node child : el.childNodes()) {
                    renderNode(child, out);
                }
            }
            case "ul", "ol" -> {
                out.append("\n");
                for (Node child : el.childNodes()) {
                    renderNode(child, out);
                }
                out.append("\n");
            }
            case "strong", "b" -> {
                out.append("**");
                for (Node child : el.childNodes()) {
                    renderNode(child, out);
                }
                out.append("**");
            }
            case "em", "i" -> {
                out.append("*");
                for (Node child : el.childNodes()) {
                    renderNode(child, out);
                }
                out.append("*");
            }
            case "h2", "h3", "h4" -> {
                out.append("\n\n#### ").append(normalizeWhitespace(el.text())).append("\n\n");
            }
            default -> {
                // Tags sem equivalente (a, span, div...): renderiza apenas os filhos.
                for (Node child : el.childNodes()) {
                    renderNode(child, out);
                }
            }
        }
    }

    /** Sobe pela árvore DOM verificando se o nó está dentro de um {@code <pre>}. */
    private boolean isInsidePre(Node node) {
        Node parent = node.parent();
        while (parent != null) {
            if (parent instanceof Element el && "pre".equalsIgnoreCase(el.tagName())) {
                return true;
            }
            parent = parent.parent();
        }
        return false;
    }

    // =====================================================================================
    // 4) UTILITÁRIOS
    // =====================================================================================

    /**
     * Normaliza uma assinatura Java: troca espaços não-quebráveis ({@code &nbsp;}, U+00A0),
     * muito usados pelo Javadoc, por espaços comuns e colapsa espaços múltiplos.
     */
    private String cleanSignature(String text) {
        return text.replace('\u00A0', ' ')
                .replaceAll("\\s+", " ")
                .trim();
    }

    /** Mesmo tratamento de {@link #cleanSignature}, usado para textos em geral. */
    private String normalizeWhitespace(String text) {
        return text.replace('\u00A0', ' ')
                .replaceAll("\\s+", " ")
                .trim();
    }

    /**
     * Plano B para descobrir o pacote quando o atributo {@code title} não estiver no formato esperado.
     * Ex.: {@code java.base/java/lang/ScopedValue.html} → remove o arquivo e o diretório do
     * módulo (identificado por conter ".") → {@code java.lang}.
     */
    private String inferPackageFromHref(String href) {
        int lastSlash = href.lastIndexOf('/');
        if (lastSlash <= 0) {
            return "";
        }
        String dir = href.substring(0, lastSlash);
        int firstSlash = dir.indexOf('/');
        if (firstSlash > 0 && dir.substring(0, firstSlash).contains(".")) {
            dir = dir.substring(firstSlash + 1);
        }
        return dir.replace('/', '.');
    }

    /**
     * Descobre o módulo JPMS pelo prefixo do caminho.
     * Ex.: href {@code java.net.http/java/net/http/HttpClient.html} e pacote {@code java.net.http}
     * → procura {@code "java/net/http/"} no href → o que vem antes (sem a barra) é o módulo
     * {@code java.net.http}. Se o prefixo contiver "/", não é um módulo válido e retorna vazio.
     */
    private String inferModuleFromHref(String href, String packageName) {
        if (packageName.isEmpty()) {
            return "";
        }
        String pkgPath = packageName.replace('.', '/') + "/";
        int idx = href.indexOf(pkgPath);
        if (idx > 1) {
            String prefix = href.substring(0, idx - 1);
            if (!prefix.contains("/")) {
                return prefix;
            }
        }
        return "";
    }

    /**
     * Truncamento inteligente para classes gigantes (ex.: {@code java.awt.Component}).
     *
     * <p>Passo-a-passo:</p>
     * <ol>
     *   <li>Se o conteúdo couber no limite (ou o limite for ≤ 0), retorna sem alterações.</li>
     *   <li>Procura a última quebra de linha antes do limite, para não cortar no meio de uma frase.
     *       Se essa quebra estiver muito cedo (antes da metade do limite), corta exatamente no limite.</li>
     *   <li>Acrescenta um aviso orientando a LLM a chamar novamente a tool com {@code methodName},
     *       para obter só o trecho de que precisa.</li>
     * </ol>
     */
    private String truncateSmartly(String content, int maxChars, String fqcn) {
        if (maxChars <= 0 || content.length() <= maxChars) {
            return content;
        }
        int cut = content.lastIndexOf('\n', maxChars);
        if (cut < maxChars / 2) {
            cut = maxChars;
        }
        return content.substring(0, cut).stripTrailing()
                + "\n\n---\n_Output truncated at " + maxChars + " characters. "
                + "Call `get_jdk25_class_details` with `fullyQualifiedClassName=\"" + fqcn
                + "\"` and a specific `methodName` to inspect individual methods in full._";
    }
}
