package com.scenic.ticketing.catalog;

import com.github.benmanes.caffeine.cache.Cache;
import com.scenic.ticketing.common.api.ErrorCode;
import com.scenic.ticketing.common.exception.BusinessException;
import com.scenic.ticketing.common.money.MoneyUtils;
import com.scenic.ticketing.inventory.RedisStockService;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

@Service
public class CatalogService {

    private final ScenicSpotRepository spotRepository;
    private final TicketTypeRepository ticketTypeRepository;
    private final TicketSessionRepository sessionRepository;
    private final RedisStockService redisStockService;
    private final Cache<String, Object> localCache;

    public CatalogService(ScenicSpotRepository spotRepository,
                          TicketTypeRepository ticketTypeRepository,
                          TicketSessionRepository sessionRepository,
                          RedisStockService redisStockService,
                          @Qualifier("catalogLocalCache") Cache<String, Object> localCache) {
        this.spotRepository = spotRepository;
        this.ticketTypeRepository = ticketTypeRepository;
        this.sessionRepository = sessionRepository;
        this.redisStockService = redisStockService;
        this.localCache = localCache;
    }

    @SuppressWarnings("unchecked")
    public List<CatalogDtos.SpotView> listSpots(String city) {
        String cacheKey = "spots:" + (city == null ? "ALL" : city.trim());
        Object cached = localCache.getIfPresent(cacheKey);
        if (cached != null) {
            return (List<CatalogDtos.SpotView>) cached;
        }
        List<ScenicSpotEntity> entities = (city == null || city.isBlank())
                ? spotRepository.findByStatusOrderByIdAsc("ACTIVE")
                : spotRepository.findByCityAndStatusOrderByIdAsc(city.trim(), "ACTIVE");
        List<CatalogDtos.SpotView> views = entities.stream()
                .map(s -> new CatalogDtos.SpotView(
                        s.getId(), s.getCode(), s.getName(), s.getCity(),
                        s.getAddress(), s.getDescription(), s.getDailyCapacity(), s.getStatus()))
                .toList();
        localCache.put(cacheKey, views);
        return views;
    }

    @SuppressWarnings("unchecked")
    public List<CatalogDtos.TicketTypeView> listTicketTypes(Long spotId) {
        String cacheKey = "tt:" + spotId;
        Object cached = localCache.getIfPresent(cacheKey);
        if (cached != null) {
            return (List<CatalogDtos.TicketTypeView>) cached;
        }
        List<CatalogDtos.TicketTypeView> views = ticketTypeRepository.findBySpotIdAndStatusOrderByIdAsc(spotId, "ACTIVE")
                .stream()
                .map(t -> new CatalogDtos.TicketTypeView(
                        t.getId(), t.getSpotId(), t.getCode(), t.getName(),
                        t.getBasePriceCents(), MoneyUtils.formatYuan(t.getBasePriceCents()),
                        t.getMaxPerOrder(), t.getRefundPolicy(), t.getStatus()))
                .toList();
        localCache.put(cacheKey, views);
        return views;
    }

    @SuppressWarnings("unchecked")
    public List<CatalogDtos.SessionView> listSessions(Long spotId, LocalDate visitDate, Long ticketTypeId) {
        LocalDate targetDate = visitDate != null ? visitDate : LocalDate.now();
        String metaKey = "sess_meta:" + spotId + ":" + targetDate + ":" + (ticketTypeId == null ? "ALL" : ticketTypeId);

        List<TicketSessionEntity> sessions = (List<TicketSessionEntity>) localCache.getIfPresent(metaKey);
        if (sessions == null) {
            sessions = ticketTypeId == null
                    ? sessionRepository.findBySpotIdAndVisitDateOrderByStartTimeAscTicketTypeIdAsc(spotId, targetDate)
                    : sessionRepository.findBySpotIdAndVisitDateAndTicketTypeIdOrderByStartTimeAsc(spotId, targetDate, ticketTypeId);
            localCache.put(metaKey, sessions);
        }

        List<Long> ids = sessions.stream().map(TicketSessionEntity::getId).toList();
        Map<Long, Integer> liveStocks = redisStockService.getCachedStocksBatch(ids);

        return sessions.stream().map(s -> {
            int avail = liveStocks.getOrDefault(s.getId(), s.getAvailableStock());
            return toSessionView(s, avail);
        }).toList();
    }

    public CatalogDtos.SessionView getSession(Long sessionId) {
        TicketSessionEntity s = getSessionMetadataCached(sessionId);
        getTicketTypeCached(s.getTicketTypeId());
        Integer live = redisStockService.getCachedStock(sessionId);
        int avail = live != null ? live : s.getAvailableStock();
        return toSessionView(s, avail);
    }

    public TicketSessionEntity getSessionMetadataCached(Long sessionId) {
        String key = "sess_one:" + sessionId;
        Object cached = localCache.getIfPresent(key);
        if (cached instanceof TicketSessionEntity entity) {
            return entity;
        }
        TicketSessionEntity entity = sessionRepository.findById(sessionId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Ticket session not found: " + sessionId));
        localCache.put(key, entity);
        return entity;
    }

    public TicketTypeEntity getTicketTypeCached(Long ticketTypeId) {
        String key = "tt_one:" + ticketTypeId;
        Object cached = localCache.getIfPresent(key);
        if (cached instanceof TicketTypeEntity entity) {
            return entity;
        }
        TicketTypeEntity entity = ticketTypeRepository.findById(ticketTypeId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Ticket type not found: " + ticketTypeId));
        localCache.put(key, entity);
        return entity;
    }

    public void invalidateCatalogCaches() {
        localCache.invalidateAll();
    }

    public CatalogDtos.SessionView toSessionView(TicketSessionEntity s, int availableStock) {
        return new CatalogDtos.SessionView(
                s.getId(), s.getSpotId(), s.getTicketTypeId(), s.getVisitDate(),
                s.getSlotCode(), s.getStartTime(), s.getEndTime(),
                s.getBasePriceCents(), s.getCurrentPriceCents(), MoneyUtils.formatYuan(s.getCurrentPriceCents()),
                s.getTotalStock(), availableStock, s.getReservedStock(), s.getSoldStock(), s.getSaleStatus()
        );
    }
}
