package com.kant.cardhub.catalog.application;

import com.kant.cardhub.catalog.domain.Card;
import com.kant.cardhub.catalog.domain.CardLanguage;
import com.kant.cardhub.catalog.domain.CardGame;
import com.kant.cardhub.catalog.domain.CardSet;
import com.kant.cardhub.catalog.domain.CardVariant;
import com.kant.cardhub.catalog.domain.GameCode;
import com.kant.cardhub.catalog.domain.PrintType;
import com.kant.cardhub.catalog.domain.VersionType;
import com.kant.cardhub.catalog.infrastructure.CardGameRepository;
import com.kant.cardhub.catalog.infrastructure.CardRepository;
import com.kant.cardhub.catalog.infrastructure.CardSetRepository;
import com.kant.cardhub.catalog.infrastructure.CardVariantRepository;
import com.kant.cardhub.common.error.BusinessException;
import com.kant.cardhub.common.error.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import com.kant.cardhub.catalog.infrastructure.CatalogSearch;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@Transactional(readOnly = true)
public class CatalogService {

    private static final Logger audit = LoggerFactory.getLogger("CARDHUB_ADMIN_AUDIT");
    private CatalogSearch catalogSearch;
    @org.springframework.beans.factory.annotation.Autowired
    public void setCatalogSearch(CatalogSearch catalogSearch) { this.catalogSearch = catalogSearch; }

    private final CardGameRepository gameRepository;
    private final CardSetRepository setRepository;
    private final CardRepository cardRepository;
    private final CardVariantRepository variantRepository;
    private final Clock clock;
    private final CatalogPacks catalogPacks;
    private CatalogPreparation preparation;
    @org.springframework.beans.factory.annotation.Autowired
    public void setPreparation(CatalogPreparation preparation) { this.preparation = preparation; }

    public CatalogService(
            CardGameRepository gameRepository,
            CardSetRepository setRepository,
            CardRepository cardRepository,
            CardVariantRepository variantRepository,
            Clock clock,
            CatalogPacks catalogPacks
    ) {
        this.gameRepository = gameRepository;
        this.setRepository = setRepository;
        this.cardRepository = cardRepository;
        this.variantRepository = variantRepository;
        this.clock = clock;
        this.catalogPacks = catalogPacks;
    }

    public List<CatalogView.Game> games() {
        return gameRepository.findAll(Sort.by("name")).stream().map(CatalogService::toGame).toList();
    }

    public List<CatalogView.Set> sets(UUID gameId) {
        requireGame(gameId);
        return setRepository.findAllByGameIdOrderByReleasedAtDescNameAsc(gameId).stream()
                .map(CatalogService::toSet)
                .toList();
    }

    public List<CatalogView.Pack> packs(GameCode game, String packKey, UUID setId, VersionType versionType) {
        return catalogPacks.packs(game, packKey, setId, versionType);
    }

    public CatalogView.Page<CatalogView.CardSummary> cards(UUID setId, GameCode gameCode, String query,
            String rarity, VersionType versionType, boolean onlyListed, int page, int size) {
        return cards(setId, gameCode, query, rarity, versionType, onlyListed, null, null, "", page, size);
    }

    public CatalogView.Page<CatalogView.CardSummary> cards(UUID setId, GameCode gameCode, String query,
            String rarity, VersionType versionType, boolean onlyListed, Long minPrice, Long maxPrice,
            String sort, int page, int size) {
        return cards(setId, gameCode, query, rarity, versionType, onlyListed, minPrice, maxPrice, sort, page, size, null, null);
    }

    public CatalogView.Page<CatalogView.CardSummary> cards(UUID setId, GameCode gameCode, String query,
            String rarity, VersionType versionType, boolean onlyListed, Long minPrice, Long maxPrice,
            String sort, int page, int size, String packKey, CardLanguage language) {
        return cards(setId,gameCode,query,rarity,versionType,onlyListed,minPrice,maxPrice,sort,page,size,packKey,language,null);
    }

    public CatalogView.Page<CatalogView.CardSummary> cards(UUID setId, GameCode gameCode, String query,
            String rarity, VersionType versionType, boolean onlyListed, Long minPrice, Long maxPrice,
            String sort, int page, int size, String packKey, CardLanguage language,
            com.kant.cardhub.listing.domain.CardCondition condition) {
        return cards(setId,gameCode,query,rarity,versionType,onlyListed,minPrice,maxPrice,sort,page,size,packKey,language,condition,null,null,null);
    }

    public CatalogView.Page<CatalogView.CardSummary> cards(UUID setId, GameCode gameCode, String query,
            String rarity, VersionType versionType, boolean onlyListed, Long minPrice, Long maxPrice,
            String sort, int page, int size, String packKey, CardLanguage language,
            com.kant.cardhub.listing.domain.CardCondition condition,String color,Integer cost,String cardType) {
        if (setId != null && !setRepository.existsById(setId)) throw notFound("카드 세트를 찾을 수 없습니다.");
        List<UUID> scope = setId == null ? List.of() : List.of(setId);
        if (packKey != null) {
            var packSets = catalogPacks.setIds(gameCode, packKey);
            if (packSets.isEmpty()) throw notFound("카드팩을 찾을 수 없습니다.");
            scope = setId == null ? packSets : packSets.stream().filter(setId::equals).toList();
            if (scope.isEmpty()) return new CatalogView.Page<>(List.of(), page, size, 0, 0);
        }
        String searchText = query == null ? "" : query.strip();
        String rarityCode = rarity == null ? "" : rarity.strip().toUpperCase(Locale.ROOT);
        var result = catalogSearch.find(scope,gameCode,searchText,rarityCode,language,
                language == null ? "" : CatalogPacks.sourcePrefix(language),versionType,onlyListed,minPrice,maxPrice,sort,page,size,condition,color,cost,cardType);
        var cardIds = result.rows().stream().map(CatalogSearch.Row::card).toList();
        var cards = byId(cardRepository.findAllById(cardIds), Card::getId);
        var sets = byId(setRepository.findAllById(cards.values().stream().map(Card::getCardSetId).distinct().toList()), CardSet::getId);
        var games = byId(gameRepository.findAllById(sets.values().stream().map(CardSet::getGameId).distinct().toList()), CardGame::getId);
        var ids = result.rows().stream().map(CatalogSearch.Row::printing).filter(Objects::nonNull).toList();
        var variants = byId(variantRepository.findAllById(ids), CardVariant::getId);
        var other=catalogSearch.otherAsks(cardIds,condition,minPrice,maxPrice);
        var allAsks = ids.isEmpty() ? Map.<UUID,Map<CardLanguage,CatalogView.EditionAsk>>of()
                : asksByEdition(cardRepository.asksForPrintings(ids,condition==null?-1:condition.ordinal(),minPrice==null?0L:minPrice,maxPrice==null?Long.MAX_VALUE:maxPrice));
        var items = result.rows().stream().map(row -> {
            Card card = cards.get(row.card());
            CardSet set = sets.get(card.getCardSetId());
            GameCode game = games.get(set.getGameId()).getCode();
            CardVariant printing = row.printing() == null ? null : variants.get(row.printing());
            var editionAsks = printing == null ? List.<CatalogView.EditionAsk>of()
                    : allAsks.getOrDefault(printing.getId(),Map.of()).values().stream()
                        .filter(a -> language==CardLanguage.EN || a.variantId().equals(printing.getId())).toList();
            String image = printing == null ? card.getImageUrl() : printing.getImageUrl();
            String preview = image!=null && image.equals(card.getImageUrl()) && card.getThumbnailUrl()!=null
                    ? card.getThumbnailUrl() : thumbnail(image);
            String source = printing==null ? null : printing.getSourceName();
            return new CatalogView.CardSummary(card.getId(),set.getId(),card.getName(),card.getCardNumber(),
                    card.getNameKo(),card.getNameEn(),card.getNameJa(),
                    printing!=null && printing.getRarity()!=null ? printing.getRarity() : card.getRarity(),
                    card.getDetailStatus(),image,preview,game,set.getName(),row.price(),catalogPacks.name(game,set),
                    editionAsks,row.printing(),printing==null?null:printing.getVersionType(),
                    printing==null?null:printing.getPrintType(),source,card.getCategory(),card.getEnergyType(),row.quote(),
                    other.getOrDefault(card.getId(),List.of()).stream().filter(a->!a.variantId().equals(row.printing())).toList(),
                    row.colors()==null?List.of():List.of(row.colors().split(",")),row.cost(),row.cardType(),row.views7d(),row.views30d(),row.watches30d());
        }).toList();
        return new CatalogView.Page<>(items,page,size,result.total(),(int)((result.total()+size-1)/size));
    }

    private static Map<UUID, Map<CardLanguage, CatalogView.EditionAsk>> asksByEdition(List<CardRepository.Ask> rows) {
        var result = new HashMap<UUID, Map<CardLanguage, CatalogView.EditionAsk>>();
        for (var row : rows) {
            result.computeIfAbsent(row.getCardId(), ignored -> new EnumMap<>(CardLanguage.class))
                    .putIfAbsent(row.getLanguage(), new CatalogView.EditionAsk(row.getLanguage(), row.getPrice(), row.getVariantId()));
        }
        return result;
    }

    public List<String> rarities(GameCode gameCode) {
        return cardRepository.rarities(gameCode);
    }

    @Transactional
    public CatalogView.CardDetail card(UUID cardId) {
        if (preparation != null && cardRepository.existsById(cardId)) preparation.prepare(cardId, false);
        Card card = cardRepository.findById(cardId).orElseThrow(() -> notFound("카드를 찾을 수 없습니다."));
        List<CatalogView.Variant> variants = variantRepository.findAllByCardIdOrderByLanguageAscVersionAsc(cardId)
                .stream().map(CatalogService::toVariant).toList();
        CardSet set = setRepository.findById(card.getCardSetId()).orElseThrow();
        GameCode game = gameRepository.findById(set.getGameId()).orElseThrow().getCode();
        return new CatalogView.CardDetail(
                card.getId(), card.getCardSetId(), card.getName(), card.getCardNumber(),
                card.getNameKo(), card.getNameEn(), card.getNameJa(), card.getRarity(), variants,
                card.getDetailStatus(), card.getImageUrl(), card.getThumbnailUrl(),
                game, set.getName(), catalogPacks.name(game, set),card.getCategory(),card.getEnergyType()
        );
    }

    public Map<UUID, CatalogView.VariantCard> cardsForVariants(Collection<UUID> variantIds) {
        if (variantIds.isEmpty()) return Map.of();
        var variants = variantRepository.findAllById(variantIds);
        var cards = byId(cardRepository.findAllById(variants.stream().map(CardVariant::getCardId).distinct().toList()), Card::getId);
        var sets=byId(setRepository.findAllById(cards.values().stream().map(Card::getCardSetId).distinct().toList()),CardSet::getId);
        return variants.stream().collect(Collectors.toMap(CardVariant::getId, variant -> {
            Card card = cards.get(variant.getCardId());
            String name = card.getNameKo()!=null ? card.getNameKo() :
                    Objects.toString(variant.getSourceName(),card.getName());
            return new CatalogView.VariantCard(card.getId(), name, variant.getLanguage(), variant.isSellerDeclared()?variant.getVersionType().name():variant.getVersion(), variant.getPrintType(),
                    variant.getId(),card.getCardSetId(),sets.get(card.getCardSetId()).getName(),card.getCardNumber(),
                    Objects.toString(variant.getRarity(),card.getRarity()),variant.getVersionType(),variant.getSourceName(),
                    variant.getImageUrl(),variant.getLanguage()==CardLanguage.EN?variant.getId():variant.getEnglishVariantId());
        }));
    }

    private static <T> Map<UUID, T> byId(List<T> entries, Function<T, UUID> id) {
        return entries.stream().collect(Collectors.toMap(id, Function.identity()));
    }

    public CatalogView.Page<CatalogView.Variant> variants(
            UUID gameId,
            GameCode gameCode,
            UUID setId,
            UUID cardId,
            String language,
            VersionType versionType,
            PrintType printType,
            Boolean listable,
            String rarity,
            String legacyVariantRarity,
            String query,
            int page,
            int size
    ) {
        CardLanguage normalizedLanguage = language == null || language.isBlank()
                ? null
                : CardLanguage.valueOf(language.trim().toUpperCase(Locale.ROOT));
        String normalizedRarity = normalize(rarity);
        String normalizedLegacyRarity = normalize(legacyVariantRarity);
        String normalizedQuery = normalize(query);
        var result = variantRepository.search(
                gameId, gameCode, setId, cardId, normalizedLanguage, versionType, printType, listable,
                normalizedRarity, normalizedLegacyRarity, normalizedQuery,
                PageRequest.of(page, size)
        );
        return new CatalogView.Page<>(
                result.getContent().stream().map(CatalogService::toVariant).toList(),
                result.getNumber(), result.getSize(), result.getTotalElements(), result.getTotalPages()
        );
    }

    @Transactional
    public CatalogView.Variant variant(UUID variantId) {
        CardVariant variant = requireVariant(variantId);
        if (preparation != null) preparation.prepare(variant.getCardId(), false);
        return toVariant(variant);
    }

    public List<CatalogView.PrintingEdition> variantEditions(UUID variantId) {
        CardVariant selected = variantRepository.findByOfficialVariantId(variantId).orElseGet(()->requireVariant(variantId));
        CardVariant english = selected;
        if (selected.getLanguage() != CardLanguage.EN) {
            UUID englishId = selected.getEnglishVariantId();
            if (englishId == null) return List.of(toPrintingEdition(selected));
            english = requireVariant(englishId);
        }
        UUID gameId = variantRepository.gameIdOf(english.getId());
        if (selected != english && !matchesEnglishEdition(english, selected, gameId)) {
            return List.of(toPrintingEdition(selected));
        }

        Map<CardLanguage, CatalogView.PrintingEdition> editions = new EnumMap<>(CardLanguage.class);
        editions.put(CardLanguage.EN, toPrintingEdition(english));
        for (CardVariant variant : variantRepository.findAllByEnglishVariantId(english.getId())) {
            if (matchesEnglishEdition(english, variant, gameId)) {
                editions.put(variant.getLanguage(), toPrintingEdition(variant));
            }
        }
        return List.copyOf(editions.values());
    }

    @Transactional
    public CatalogView.PrintingEdition setEnglishEdition(UUID adminId, UUID variantId, UUID englishVariantId) {
        CardVariant variant = requireVariant(variantId);
        if (variant.isSellerDeclared() || variantRepository.findByOfficialVariantId(variantId).isPresent())
            throw new BusinessException(ErrorCode.CONFLICT, "거래용 판본의 연결은 고정됩니다.");
        if (englishVariantId != null) {
            CardVariant english = variantRepository.lockPrinting(englishVariantId)
                    .orElseThrow(()->notFound("영문판을 찾을 수 없습니다."));
            if (variantRepository.findAllByEnglishVariantId(englishVariantId).stream().anyMatch(
                    v->v.getLanguage()==variant.getLanguage() && !v.getId().equals(variantId)))
                throw new BusinessException(ErrorCode.CONFLICT,"이미 연결된 판본이 있습니다. 운영자 판본 검증을 이용해 주세요.");
            if (!matchesEnglishEdition(english, variant, variantRepository.gameIdOf(englishVariantId))) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR, "같은 게임과 판형의 영문판을 지정해 주세요.");
            }
        }
        variant.setEnglishVariantId(englishVariantId, clock.instant());
        log(adminId, "CATALOG_VARIANT_ENGLISH_EDITION", variantId);
        return toPrintingEdition(variant);
    }

    private boolean matchesEnglishEdition(CardVariant english, CardVariant localized, UUID gameId) {
        return english.getLanguage() == CardLanguage.EN && localized.getLanguage() != CardLanguage.EN
                && english.getVersionType() == localized.getVersionType() && english.getPrintType() == localized.getPrintType()
                && gameId != null && gameId.equals(variantRepository.gameIdOf(localized.getId()));
    }

    private static CatalogView.PrintingEdition toPrintingEdition(CardVariant variant) {
        return new CatalogView.PrintingEdition(variant.getLanguage(), variant.getCardId(), variant.getId(), variant.isSellerDeclared(),variant.getOfficialVariantId());
    }
    @Transactional
    public CatalogView.CardDetail prepare(UUID cardId) {
        if (!cardRepository.existsById(cardId)) throw notFound("카드를 찾을 수 없습니다.");
        if (preparation != null) preparation.prepare(cardId,true);
        return card(cardId);
    }

    public boolean variantExists(UUID variantId) {
        return variantRepository.existsById(variantId);
    }

    /** Serialize first publication in each language on the exact artwork, even across API instances. */
    @Transactional
    public UUID tradingEdition(UUID englishId, CardLanguage language) {
        var anchor = variantRepository.lockPrinting(englishId).orElseThrow(() -> notFound("영문판을 찾을 수 없습니다."));
        if (anchor.getLanguage() != CardLanguage.EN || language == null)
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "영문 예시 인쇄본과 판매 언어를 선택해 주세요.");
        requireListable(englishId);
        if (language == CardLanguage.EN) return englishId;
        for (var linked : variantRepository.findAllByEnglishVariantId(englishId)) {
            if (linked.getLanguage() != language) continue;
            if (!matchesEnglishEdition(anchor, linked, variantRepository.gameIdOf(englishId)))
                throw new BusinessException(ErrorCode.CONFLICT, "판본 연결을 확인해 주세요.");
            requireListable(linked.getId());
            return linked.getId();
        }
        return variantRepository.saveAndFlush(anchor.declaredEdition(language, clock.instant())).getId();
    }

    public void requireListable(UUID variantId) {
        CardVariant variant = variantRepository.findById(variantId)
                .orElseThrow(() -> notFound("카드 variant를 찾을 수 없습니다."));
        if (variantRepository.findByOfficialVariantId(variantId).isPresent())
            throw new BusinessException(ErrorCode.CONFLICT,"검증된 거래용 판본으로 등록해 주세요.");
        if (!variant.isListable() || !"READY".equals(cardRepository.findById(variant.getCardId()).orElseThrow().getDetailStatus())) {
            throw new BusinessException(
                    ErrorCode.BUSINESS_RULE_VIOLATION,
                    "현재 매물 등록이 허용되지 않은 카드 variant입니다."
            );
        }
    }

    @Transactional
    public CatalogView.Game createGame(UUID adminId, String name, String slug, GameCode code) {
        if (gameRepository.findBySlug(slug.trim().toLowerCase(Locale.ROOT)).isPresent()) {
            throw new BusinessException(ErrorCode.CONFLICT, "이미 사용 중인 게임 slug입니다.");
        }
        if (gameRepository.findByCode(code).isPresent()) {
            throw new BusinessException(ErrorCode.CONFLICT, "이미 사용 중인 게임 code입니다.");
        }
        CatalogView.Game result = toGame(gameRepository.save(CardGame.create(name, slug, code, clock.instant())));
        log(adminId, "CATALOG_GAME_CREATE", result.id());
        return result;
    }

    @Transactional
    public CatalogView.Set createSet(UUID adminId, UUID gameId, String name, String code, LocalDate releasedAt) {
        requireGame(gameId);
        CatalogView.Set result = toSet(
                setRepository.save(CardSet.create(gameId, name, code, releasedAt, clock.instant()))
        );
        log(adminId, "CATALOG_SET_CREATE", result.id());
        return result;
    }

    @Transactional
    public CatalogView.Game updateGame(UUID adminId, UUID gameId, String name, String slug, GameCode code) {
        CardGame game = gameRepository.findById(gameId)
                .orElseThrow(() -> notFound("카드 게임을 찾을 수 없습니다."));
        game.update(name, slug, code, clock.instant());
        CatalogView.Game result = toGame(game);
        log(adminId, "CATALOG_GAME_UPDATE", result.id());
        return result;
    }

    @Transactional
    public CatalogView.Set updateSet(
            UUID adminId,
            UUID setId,
            UUID gameId,
            String name,
            String code,
            LocalDate releasedAt
    ) {
        requireGame(gameId);
        CardSet set = setRepository.findById(setId)
                .orElseThrow(() -> notFound("카드 세트를 찾을 수 없습니다."));
        set.update(gameId, name, code, releasedAt, clock.instant());
        CatalogView.Set result = toSet(set);
        log(adminId, "CATALOG_SET_UPDATE", result.id());
        return result;
    }

    @Transactional
    public CatalogView.CardSummary updateCard(
            UUID adminId,
            UUID cardId,
            UUID setId,
            String name,
            String cardNumber,
            String nameKo,
            String nameEn,
            String nameJa,
            String rarity
    ) {
        if (!setRepository.existsById(setId)) {
            throw notFound("카드 세트를 찾을 수 없습니다.");
        }
        Card card = cardRepository.findById(cardId)
                .orElseThrow(() -> notFound("카드를 찾을 수 없습니다."));
        card.update(setId, name, cardNumber, nameKo, nameEn, nameJa, rarity, clock.instant());
        CatalogView.CardSummary result = toCardSummary(card);
        log(adminId, "CATALOG_CARD_UPDATE", result.id());
        return result;
    }

    @Transactional
    public CatalogView.CardSummary createCard(
            UUID adminId,
            UUID setId,
            String name,
            String cardNumber,
            String nameKo,
            String nameEn,
            String nameJa,
            String rarity
    ) {
        if (!setRepository.existsById(setId)) throw notFound("카드 세트를 찾을 수 없습니다.");
        CatalogView.CardSummary result = toCardSummary(cardRepository.save(Card.create(
                setId, name, cardNumber, nameKo, nameEn, nameJa, rarity, clock.instant()
        )));
        log(adminId, "CATALOG_CARD_CREATE", result.id());
        return result;
    }

    @Transactional
    public CatalogView.Variant createVariant(
            UUID adminId,
            UUID cardId,
            String language,
            String version,
            String rarity,
            String imageUrl,
            VersionType versionType,
            PrintType printType,
            Boolean listable
    ) {
        if (!cardRepository.existsById(cardId)) throw notFound("카드를 찾을 수 없습니다.");
        VersionType normalizedVersionType = versionType == null ? VersionType.NORMAL : versionType;
        PrintType normalizedPrintType = printType == null
                ? inferLegacyPrintType(version, rarity)
                : printType;
        CatalogView.Variant result = toVariant(variantRepository.save(
                CardVariant.create(
                        cardId, language, version, rarity, imageUrl,
                        normalizedVersionType, normalizedPrintType,
                        listable == null || listable, clock.instant()
                )
        ));
        log(adminId, "CATALOG_VARIANT_CREATE", result.id());
        return result;
    }

    @Transactional
    public CatalogView.Variant updateVariant(
            UUID adminId,
            UUID variantId,
            String language,
            String version,
            String rarity,
            String imageUrl,
            VersionType versionType,
            PrintType printType,
            boolean listable
    ) {
        CardVariant variant = variantRepository.lockPrinting(variantId).orElseThrow(()->notFound("판본을 찾을 수 없습니다."));
        boolean changed = !variant.getLanguage().name().equalsIgnoreCase(language) || !variant.getVersion().equals(version)
                || variant.getVersionType()!=versionType || variant.getPrintType()!=printType;
        if (variant.isSellerDeclared() || changed && (variant.getEnglishVariantId()!=null ||
                !variantRepository.findAllByEnglishVariantId(variantId).isEmpty() || variantRepository.inUse(variantId) || variantRepository.findByOfficialVariantId(variantId).isPresent()))
            throw new BusinessException(ErrorCode.CONFLICT,"연결됐거나 거래에 사용한 판본 정보는 변경할 수 없습니다.");
        variant.update(
                language, version, rarity, imageUrl, versionType, printType, listable, clock.instant()
        );
        CatalogView.Variant result = toVariant(variant);
        log(adminId, "CATALOG_VARIANT_UPDATE", result.id());
        return result;
    }

    @Transactional
    public CatalogView.Variant setVariantListable(UUID adminId, UUID variantId, boolean listable) {
        CardVariant variant = requireVariant(variantId);
        variant.setListable(listable, clock.instant());
        CatalogView.Variant result = toVariant(variant);
        audit.info(
                "actorId={} action=CATALOG_VARIANT_LISTABILITY_UPDATE targetId={} listable={}",
                adminId, result.id(), result.listable()
        );
        return result;
    }

    private void requireGame(UUID id) {
        if (!gameRepository.existsById(id)) throw notFound("카드 게임을 찾을 수 없습니다.");
    }

    private CardVariant requireVariant(UUID id) {
        return variantRepository.findById(id)
                .orElseThrow(() -> notFound("카드 variant를 찾을 수 없습니다."));
    }

    private static BusinessException notFound(String message) {
        return new BusinessException(ErrorCode.CATALOG_NOT_FOUND, message);
    }

    private static CatalogView.Game toGame(CardGame game) {
        return new CatalogView.Game(game.getId(), game.getName(), game.getSlug(), game.getCode());
    }

    private static CatalogView.Set toSet(CardSet set) {
        return new CatalogView.Set(set.getId(), set.getGameId(), set.getName(), set.getCode(), set.getReleasedAt());
    }

    private static CatalogView.CardSummary toCardSummary(Card card) {
        return new CatalogView.CardSummary(
                card.getId(), card.getCardSetId(), card.getName(), card.getCardNumber(),
                card.getNameKo(), card.getNameEn(), card.getNameJa(), card.getRarity(),
                card.getDetailStatus(), card.getImageUrl(), card.getThumbnailUrl(), null, null, null, null, List.of(), null, null, null, null, card.getCategory(), card.getEnergyType(),null,List.of(),List.of(),null,null,0,0,0
        );
    }

    private static CatalogView.Variant toVariant(CardVariant variant) {
        return new CatalogView.Variant(
                variant.getId(), variant.getLanguage(), variant.isSellerDeclared()?variant.getVersionType().name():variant.getVersion(), variant.getRarity(), variant.getImageUrl(),
                variant.getCardId(), variant.getVersionType(), variant.getPrintType(), variant.isListable(),
                variant.getSourceImageId(), variant.getEffect(), variant.getGameAttributes(), thumbnail(variant.getImageUrl()),
                variant.isSellerDeclared(), variant.getLanguage()==CardLanguage.EN ? variant.getId() : variant.getEnglishVariantId(), variant.getSourceName()
        );
    }

    private static String thumbnail(String url) {
        return url == null ? null : url.replaceAll("(https://assets\\.tcgdex\\.net/.+)/high\\.(?:png|webp|jpg)$", "$1/low.webp");
    }

    private static String normalize(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private void log(UUID adminId, String action, UUID targetId) {
        audit.info("actorId={} action={} targetId={}", adminId, action, targetId);
    }

    private static String normalizeUpper(String value) {
        String normalized = normalize(value);
        return normalized == null ? null : normalized.toUpperCase(Locale.ROOT);
    }

    private static PrintType inferLegacyPrintType(String version, String rarity) {
        String text = (version == null ? "" : version) + " " + (rarity == null ? "" : rarity);
        return text.toUpperCase(Locale.ROOT).contains("HOLO") ? PrintType.HOLO : PrintType.NORMAL;
    }
}
