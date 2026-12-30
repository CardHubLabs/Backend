package com.kant.cardhub.catalog.infrastructure;

import com.kant.cardhub.catalog.domain.CardSet;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface CardSetRepository extends JpaRepository<CardSet, UUID> {
    @org.springframework.data.jpa.repository.Query("select s from CardSet s where s.gameId=:gameId order by s.releasedAt desc nulls last,s.name,s.id")
    List<CardSet> findAllByGameIdOrderByReleasedAtDescNameAsc(UUID gameId);
}
