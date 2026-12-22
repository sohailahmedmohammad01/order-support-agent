package dev.ordersupport.orders;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

record Order(
        String id,
        String customer,
        LocalDate placedOn,
        LocalDate expectedOn,
        LocalDate deliveredOn,
        BigDecimal shipping,
        String note,
        List<Item> items) {

    record Item(String id, String name, String category, BigDecimal price, boolean finalSale) {}

    String status(LocalDate today) {
        if (deliveredOn != null) {
            return "delivered";
        }
        return today.isAfter(expectedOn) ? "late" : "on the way";
    }
}
