package com.nazjara.brewery.order.internal;

import org.jmolecules.ddd.annotation.ValueObject;

/**
 * One line of a {@link BeerOrder}, mapped to table {@code order_line}.
 *
 * @param upc      universal product code of the beer
 * @param quantity number of units
 */
@ValueObject
public record OrderLine(String upc, int quantity) {
}
