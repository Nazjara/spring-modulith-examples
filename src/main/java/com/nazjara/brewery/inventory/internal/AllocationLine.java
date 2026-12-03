package com.nazjara.brewery.inventory.internal;

import org.jmolecules.ddd.annotation.ValueObject;

/**
 * Quantity of one beer reserved by an {@link Allocation}, mapped to table {@code allocation_line}.
 *
 * @param upc      universal product code of the beer
 * @param quantity reserved units
 */
@ValueObject
public record AllocationLine(String upc, int quantity) {
}
