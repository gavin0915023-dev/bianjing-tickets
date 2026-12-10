package com.scenic.ticketing.catalog;

import com.scenic.ticketing.common.api.ApiResponse;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;

@RestController
@RequestMapping("/api/v1")
public class CatalogController {

    private final CatalogService catalogService;

    public CatalogController(CatalogService catalogService) {
        this.catalogService = catalogService;
    }

    @GetMapping("/spots")
    public ApiResponse<List<CatalogDtos.SpotView>> listSpots(@RequestParam(required = false) String city) {
        return ApiResponse.ok(catalogService.listSpots(city));
    }

    @GetMapping("/spots/{spotId}/ticket-types")
    public ApiResponse<List<CatalogDtos.TicketTypeView>> listTicketTypes(@PathVariable Long spotId) {
        return ApiResponse.ok(catalogService.listTicketTypes(spotId));
    }

    @GetMapping("/sessions")
    public ApiResponse<List<CatalogDtos.SessionView>> listSessions(
            @RequestParam Long spotId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate visitDate,
            @RequestParam(required = false) Long ticketTypeId) {
        return ApiResponse.ok(catalogService.listSessions(spotId, visitDate, ticketTypeId));
    }

    @GetMapping("/sessions/{sessionId}")
    public ApiResponse<CatalogDtos.SessionView> getSession(@PathVariable Long sessionId) {
        return ApiResponse.ok(catalogService.getSession(sessionId));
    }
}
