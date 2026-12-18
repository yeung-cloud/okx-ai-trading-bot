package com.example.quant.news;

import com.example.quant.market.MarketType;
import com.example.quant.news.dto.NewsItem;
import java.util.List;

public interface NewsSourceAdapter {
    List<NewsItem> search(MarketType marketType, String symbol, String name, List<String> keywords, int maxResults, int lookbackHours);

    /** Risk callers must be able to distinguish incomplete coverage from a verified empty result. */
    default List<NewsItem> searchForRisk(MarketType marketType, String symbol, String name,
                                         List<String> keywords, int maxResults, int lookbackHours) {
        return search(marketType, symbol, name, keywords, maxResults, lookbackHours);
    }
}
