package com.kant.cardhub.listing.infrastructure;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import org.hibernate.annotations.Immutable;
import org.hibernate.annotations.Subselect;
import java.util.UUID;

/** Projections and listing searches use the same eligibility rules as the market. */
@Entity
@Immutable
@Subselect("select id from available_listings")
public class AvailableListing {
    @Id private UUID id;
}
