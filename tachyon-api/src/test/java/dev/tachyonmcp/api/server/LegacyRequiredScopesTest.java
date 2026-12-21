/* Copyright (c) 2026 Konstantin Pavlov/IT Staff and contributors. */
package dev.tachyonmcp.api.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;

import dev.tachyonmcp.api.server.features.prompts.PromptDescriptor;
import dev.tachyonmcp.api.server.features.resources.ResourceDescriptor;
import dev.tachyonmcp.api.server.features.resources.ResourceTemplateDescriptor;
import java.util.List;
import org.junit.jupiter.api.Test;

class LegacyRequiredScopesTest {
    @Test
    void legacyDescriptorsRequireNoScopes() {
        assertThat(mock(ServerFeature.Descriptor.class, CALLS_REAL_METHODS).requiredScopes())
                .isEmpty();
        assertThat(mock(PromptDescriptor.class, CALLS_REAL_METHODS).requiredScopes())
                .isEmpty();
        assertThat(mock(ResourceDescriptor.class, CALLS_REAL_METHODS).requiredScopes())
                .isEmpty();
        assertThat(mock(ResourceTemplateDescriptor.class, CALLS_REAL_METHODS).requiredScopes())
                .isEmpty();
    }

    @Test
    void legacyBuildersAcceptEmptyScopesAndRejectNonemptyScopes() {
        var prompt = mock(PromptDescriptor.Builder.class, CALLS_REAL_METHODS);
        assertThat(prompt.requiredScopes(List.of())).isSameAs(prompt);
        assertThat(prompt.requiredScopes()).isSameAs(prompt);
        assertThatThrownBy(() -> prompt.requiredScopes(List.of("read")))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> prompt.requiredScopes("read")).isInstanceOf(UnsupportedOperationException.class);

        var resource = mock(ResourceDescriptor.Builder.class, CALLS_REAL_METHODS);
        assertThat(resource.requiredScopes(List.of())).isSameAs(resource);
        assertThat(resource.requiredScopes()).isSameAs(resource);
        assertThatThrownBy(() -> resource.requiredScopes(List.of("read")))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> resource.requiredScopes("read")).isInstanceOf(UnsupportedOperationException.class);

        var template = mock(ResourceTemplateDescriptor.Builder.class, CALLS_REAL_METHODS);
        assertThat(template.requiredScopes(List.of())).isSameAs(template);
        assertThat(template.requiredScopes()).isSameAs(template);
        assertThatThrownBy(() -> template.requiredScopes(List.of("read")))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> template.requiredScopes("read")).isInstanceOf(UnsupportedOperationException.class);
    }
}
