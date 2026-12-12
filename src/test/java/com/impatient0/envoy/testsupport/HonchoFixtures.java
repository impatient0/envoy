package com.impatient0.envoy.testsupport;

import com.impatient0.envoy.honcho.HttpHonchoClient;
import java.net.http.HttpClient;
import java.time.Duration;
import tools.jackson.databind.json.JsonMapper;

/**
 * Test-only constructors and defaults for Honcho clients, keeping test convenience out of
 * {@code src/main} constructors.
 */
public final class HonchoFixtures {

    private HonchoFixtures() {}

    public static HttpHonchoClient httpHonchoClient(
            HttpClient httpClient,
            JsonMapper jsonMapper,
            String baseUrl,
            String apiKey,
            Duration requestTimeout) {
        return new HttpHonchoClient(httpClient, jsonMapper, baseUrl, apiKey, requestTimeout, requestTimeout);
    }
}
