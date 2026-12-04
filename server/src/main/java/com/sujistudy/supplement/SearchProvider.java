package com.sujistudy.supplement;

import java.net.URI;
import java.util.List;

public interface SearchProvider {
    SearchResult search(String query);

    record SearchResult(String summary, List<SearchSource> sources) {
        public SearchResult {
            if (summary == null || summary.isBlank() || sources == null || sources.isEmpty()) {
                throw new IllegalArgumentException("联网检索结果缺少摘要或来源");
            }
            sources = List.copyOf(sources);
        }
    }

    record SearchSource(String title, String url) {
        public SearchSource {
            url = url == null ? "" : url.strip();
            URI uri = URI.create(url);
            String scheme = uri.getScheme();
            if (!("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                    || uri.getHost() == null || uri.getRawUserInfo() != null) {
                throw new IllegalArgumentException("来源链接必须为有效的 HTTP 或 HTTPS 地址");
            }
            title = title == null || title.isBlank() ? url : title.strip();
        }
    }
}
