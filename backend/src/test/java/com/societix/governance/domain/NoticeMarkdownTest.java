package com.societix.governance.domain;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** SOC-166: notice bodies are Markdown rendered with an allow-list, never raw HTML. */
class NoticeMarkdownTest {

    @Test
    void rendersTheAllowedMarkdown() {
        String html = NoticeMarkdown.toHtml("""
                # Water cut
                The tank is cleaned on **Saturday** from *10 am*.
                Store water the night before.

                - Block A
                - Block B

                1. Close taps
                2. Report leaks to `secretary`

                Details: [the schedule](https://example.org/tank?x=1&y=2).
                """);

        assertThat(html).isEqualTo("""
                <h2>Water cut</h2>
                <p>The tank is cleaned on <strong>Saturday</strong> from <em>10 am</em>.<br>Store water the night before.</p>
                <ul><li>Block A</li><li>Block B</li></ul>
                <ol><li>Close taps</li><li>Report leaks to <code>secretary</code></li></ol>
                <p>Details: <a href="https://example.org/tank?x=1&amp;y=2" rel="nofollow noopener noreferrer">the schedule</a>.</p>""");
    }

    @Test
    void neverRendersRawHtmlOrUnsafeLinks() {
        String html = NoticeMarkdown.toHtml("""
                <script>alert('x')</script> <img src=x onerror=alert(1)>
                [click](javascript:alert(1)) [mail](mailto:committee@example.org)
                **<b>bold</b>**""");

        assertThat(html)
                .doesNotContain("<script", "<img", "<b>", "href=\"javascript")
                .contains("&lt;script&gt;alert(&#39;x&#39;)&lt;/script&gt;")
                .contains("[click](javascript:alert(1))")
                .contains("<a href=\"mailto:committee@example.org\"")
                .contains("<strong>&lt;b&gt;bold&lt;/b&gt;</strong>");
    }

    @Test
    void plainTextKeepsTheWordsForSmsAndWhatsApp() {
        assertThat(NoticeMarkdown.toPlainText("# Notice\nSee **this** [page](https://example.org)."))
                .isEqualTo("Notice\nSee this page (https://example.org).");
    }
}
