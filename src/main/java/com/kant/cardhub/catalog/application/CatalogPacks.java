package com.kant.cardhub.catalog.application;

import com.kant.cardhub.catalog.domain.CardGame;
import com.kant.cardhub.catalog.domain.CardLanguage;
import com.kant.cardhub.catalog.domain.CardSet;
import com.kant.cardhub.catalog.domain.GameCode;
import com.kant.cardhub.catalog.domain.VersionType;
import com.kant.cardhub.catalog.infrastructure.CardGameRepository;
import com.kant.cardhub.catalog.infrastructure.CardRepository;
import com.kant.cardhub.catalog.infrastructure.CardSetRepository;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

@Component
public class CatalogPacks {
    private static final String TCGDEX = "TCGDEX:";
    private static final List<CardLanguage> EDITIONS = List.of(CardLanguage.KO, CardLanguage.JA, CardLanguage.EN);

    private final CardGameRepository games;
    private final CardSetRepository sets;
    private final CardRepository cards;
    private final Map<SourceSet, PackName> names;

    public CatalogPacks(CardGameRepository games, CardSetRepository sets, CardRepository cards, ObjectMapper mapper) {
        this.games = games;
        this.sets = sets;
        this.cards = cards;
        try (var resource = new ClassPathResource("catalog/pack-names.json").getInputStream()) {
            List<PackName> definitions = mapper.readValue(resource, new TypeReference<>() {});
            names = definitions.stream().flatMap(pack -> pack.codes().stream()
                    .map(code -> Map.entry(new SourceSet(pack.game(), code), pack)))
                    .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
        } catch (IOException exception) {
            throw new IllegalStateException("Cannot load catalog pack names", exception);
        }
    }

    public List<CatalogView.Pack> packs(GameCode gameCode, String packKey, UUID setId, VersionType versionType) {
        var groups = groups(gameCode).stream()
                .filter(group -> packKey == null || group.name().key().equals(packKey))
                .filter(group -> setId == null || group.sets().stream().anyMatch(set -> set.getId().equals(setId)))
                .toList();
        if (groups.isEmpty()) return List.of();

        var allSets = groups.stream().flatMap(group -> group.sets().stream()).toList();
        var ids = allSets.stream().map(CardSet::getId).toList();
        var registered = byEdition(cards.editionCounts(ids, versionType));
        var listed = byEdition(cards.listedEditionCounts(ids, versionType));
        if (versionType == null) {
            // Indexed TCGdex cards have a source edition before their variants are prepared.
            var indexedSets = allSets.stream().filter(set -> sourceLanguage(set) != null)
                    .collect(Collectors.toMap(CardSet::getId, CatalogPacks::sourceLanguage));
            if (!indexedSets.isEmpty()) {
                for (var count : cards.setCounts(List.copyOf(indexedSets.keySet()))) {
                    var edition = new SetEdition(count.getSetId(), indexedSets.get(count.getSetId()));
                    registered.put(edition, count.getCardCount());
                }
            }
        }
        return groups.stream().map(group -> {
            var groupIds = group.sets().stream().map(CardSet::getId).toList();
            var editions = EDITIONS.stream().map(language -> {
                var matching = groupIds.stream().filter(id -> registered.containsKey(new SetEdition(id, language))).toList();
                return new CatalogView.PackEdition(language, matching,
                        count(registered, matching, language), count(listed, matching, language));
            }).toList();
            // The pack picker expects a non-null label even when the separate sets request fails.
            String label=group.name().nameKo()!=null ? group.name().nameKo() : group.sets().getFirst().getName();
            return new CatalogView.Pack(group.name().key(), group.name().game(), label, groupIds, editions);
        }).toList();
    }

    public List<UUID> setIds(GameCode gameCode, String packKey) {
        return groups(gameCode).stream()
                .filter(group -> group.name().key().equals(packKey))
                .flatMap(group -> group.sets().stream()).map(CardSet::getId).toList();
    }

    public String name(GameCode gameCode, CardSet set) {
        return definition(gameCode, set).nameKo();
    }

    static String sourcePrefix(CardLanguage language) {
        return TCGDEX + language.name() + ":";
    }

    static CardLanguage sourceLanguage(CardSet set) {
        return EDITIONS.stream().filter(language -> set.getCode().startsWith(sourcePrefix(language)))
                .findFirst().orElse(null);
    }

    private List<Group> groups(GameCode gameCode) {
        List<CardGame> chosen = gameCode == null ? games.findAll() : games.findByCode(gameCode).stream().toList();
        Map<String, Group> groups = new LinkedHashMap<>();
        for (CardGame game : chosen) {
            for (CardSet set : sets.findAllByGameIdOrderByReleasedAtDescNameAsc(game.getId())) {
                PackName name = definition(game.getCode(), set);
                groups.computeIfAbsent(name.key(), key -> new Group(name, new ArrayList<>())).sets().add(set);
            }
        }
        return List.copyOf(groups.values());
    }

    private PackName definition(GameCode game, CardSet set) {
        var known = names.get(new SourceSet(game, set.getCode()));
        if (known != null) return known;
        String code = set.getCode();
        String label = set.getName().matches("(?s).*[가-힣].*") ? set.getName() : null;
        return new PackName(game, game.name().toLowerCase(Locale.ROOT) + ":" + code, label, List.of(code));
    }

    private static Map<SetEdition, Long> byEdition(List<CardRepository.EditionCount> rows) {
        return rows.stream().collect(Collectors.toMap(row -> new SetEdition(row.getSetId(), row.getLanguage()),
                CardRepository.SetCount::getCardCount));
    }

    private static long count(Map<SetEdition, Long> counts, List<UUID> ids, CardLanguage language) {
        return ids.stream().mapToLong(id -> counts.getOrDefault(new SetEdition(id, language), 0L)).sum();
    }

    record PackName(GameCode game, String key, String nameKo, List<String> codes) {}
    private record SourceSet(GameCode game, String code) {}
    private record Group(PackName name, List<CardSet> sets) {}
    private record SetEdition(UUID setId, CardLanguage language) {}
}
