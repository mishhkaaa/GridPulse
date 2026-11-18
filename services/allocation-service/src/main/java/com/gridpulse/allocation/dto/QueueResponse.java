package com.gridpulse.allocation.dto;

import java.util.List;

public record QueueResponse(List<QueuedRequestDto> items) {}
