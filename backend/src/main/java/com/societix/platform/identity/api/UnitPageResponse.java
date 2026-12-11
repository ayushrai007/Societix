package com.societix.platform.identity.api;

import java.util.List;

public record UnitPageResponse(List<UnitResponse> items, int page, int size, long totalElements) {}
