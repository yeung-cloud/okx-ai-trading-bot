package com.example.quant.research.shadow.flow;

/** One OKX swap order-book level. Size is in contracts, never base currency or USDT. */
public record Level(double price, double size) {
    public Level {
        if (!Double.isFinite(price) || !Double.isFinite(size) || price <= 0 || size <= 0) {
            throw new IllegalArgumentException("Invalid public book level");
        }
    }
}
