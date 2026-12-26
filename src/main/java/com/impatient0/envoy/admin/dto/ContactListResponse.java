package com.impatient0.envoy.admin.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.mission.ContactControlService;
import java.util.List;

public record ContactListResponse(
        @JsonProperty("contacts") List<ContactControlService.ContactSummary> contacts,
        @JsonProperty("favorite_chat_ids") List<Long> favoriteChatIds) {}
