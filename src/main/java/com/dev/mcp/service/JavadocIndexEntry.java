package com.dev.mcp.service;

import java.nio.file.Path;

/**
 * Representa um único tipo indexado (classe, interface, record, enum ou anotação)
 * extraído do Javadoc oficial do JDK 25.
 *
 * <p>Cada linha da tabela do arquivo {@code allclasses-index.html} vira uma instância
 * deste {@code record}. Por ser um <i>record</i> (recurso do Java 16+), ele é imutável,
 * possui {@code equals}/{@code hashCode}/{@code toString} gerados automaticamente e é
 * seguro para ser compartilhado entre várias Virtual Threads sem sincronização.</p>
 *
 * <p>Exemplo de entrada para {@code java.lang.ScopedValue}:</p>
 * <pre>{@code
 * fqcn        = "java.lang.ScopedValue"
 * simpleName  = "ScopedValue"
 * packageName = "java.lang"
 * moduleName  = "java.base"
 * kind        = "class"
 * summary     = "A value that may be safely and efficiently shared to methods..."
 * htmlFile    = /app/javadoc/docs/api/java.base/java/lang/ScopedValue.html
 * }</pre>
 *
 * @param fqcn        nome totalmente qualificado (<i>Fully Qualified Class Name</i>); chave do índice
 * @param simpleName  nome simples do tipo, já sem parâmetros genéricos (ex.: {@code ScopedValue}, e não {@code ScopedValue<T>})
 * @param packageName pacote ao qual o tipo pertence (ex.: {@code java.lang})
 * @param moduleName  módulo JPMS ao qual o pacote pertence (ex.: {@code java.base}); vazio se não identificado
 * @param kind        tipo da declaração conforme o Javadoc: {@code class}, {@code interface}, {@code enum class}, etc.
 * @param summary     resumo de uma linha exibido na tabela de índice do Javadoc
 * @param htmlFile    caminho absoluto do arquivo {@code .html} com a documentação completa do tipo
 */
public record JavadocIndexEntry(
        String fqcn,
        String simpleName,
        String packageName,
        String moduleName,
        String kind,
        String summary,
        Path htmlFile
) {
}
