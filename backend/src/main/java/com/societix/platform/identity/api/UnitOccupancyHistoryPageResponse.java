package com.societix.platform.identity.api;

import java.util.List;

public record UnitOccupancyHistoryPageResponse(
        List<UnitOccupancyHistoryResponse> items, int page, int size, long totalElements) {}
