package com.impatient0.envoy.admin.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

public record FavoriteContactsResponse(@JsonProperty("chat_ids") List<Long> chatIds) {}
