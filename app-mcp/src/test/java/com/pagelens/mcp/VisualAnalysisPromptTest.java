package com.pagelens.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.junit.jupiter.api.Test;

import io.modelcontextprotocol.spec.McpSchema.TextContent;

/** The visual_analysis prompt: defaults, arguments and validation (no server needed). */
class VisualAnalysisPromptTest {

    @Test
    void defaultsWhenNoArguments() {
        String text = text(Map.of());
        assertThat(text).contains("the connected account")
                .contains("metric reach, period last_90_days, count 3.")
                .contains("get_post_details").contains("Do not call sync_now yourself");
    }

    @Test
    void blankArgumentsFallBackToDefaults() {
        assertThat(text(Map.of("account", " ", "count", ""))).contains("count 3.").doesNotContain("account \"");
    }

    @Test
    void rejectsBadArguments() {
        assertThatThrownBy(() -> PageLensResources.visualAnalysis(Map.of("period", "last_week")))
                .hasMessageContaining("period must be one of");
        assertThatThrownBy(() -> PageLensResources.visualAnalysis(Map.of("count", "9")))
                .hasMessageContaining("1 to 5");
        assertThatThrownBy(() -> PageLensResources.visualAnalysis(Map.of("count", "many")))
                .hasMessageContaining("1 to 5");
    }

    @Test
    void declaresItsArguments() {
        assertThat(PageLensResources.visualPrompt().arguments()).extracting(a -> a.name())
                .containsExactly("account", "period", "metric", "count");
    }

    private static String text(Map<String, Object> args) {
        return ((TextContent) PageLensResources.visualAnalysis(args).messages().getFirst().content()).text();
    }
}
