package com.impatient0.envoy.runner;

import com.impatient0.envoy.media.JailedDocumentStore;
import com.impatient0.envoy.media.TurnMediaProcessor;
import com.impatient0.envoy.media.WebSearchClient;
import java.util.Objects;

/**
 * Optional external memory, media, document/web tool, and style/pragmatics ports for
 * {@link DialogTurnRunner}.
 */
public record DialogRunnerCapabilities(
        ContactMemoryProvider memoryProvider,
        TurnMediaProcessor turnMediaProcessor,
        JailedDocumentStore jailedDocumentStore,
        WebSearchClient webSearchClient,
        StyleCurationPort styleCurationPort,
        PragmaticsPort pragmaticsPort,
        StyleLibraryService styleLibraryService) {

    public DialogRunnerCapabilities {
        Objects.requireNonNull(memoryProvider, "memoryProvider must not be null");
        Objects.requireNonNull(turnMediaProcessor, "turnMediaProcessor must not be null");
        Objects.requireNonNull(jailedDocumentStore, "jailedDocumentStore must not be null");
        Objects.requireNonNull(webSearchClient, "webSearchClient must not be null");
        Objects.requireNonNull(styleCurationPort, "styleCurationPort must not be null");
        Objects.requireNonNull(pragmaticsPort, "pragmaticsPort must not be null");
        Objects.requireNonNull(styleLibraryService, "styleLibraryService must not be null");
    }
}
