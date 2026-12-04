package com.sujistudy.auth;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public class DomainListDeserializer extends JsonDeserializer<List<String>> {

    @Override
    public List<String> deserialize(JsonParser parser, DeserializationContext context) throws IOException {
        JsonToken token = parser.currentToken();
        if (token == JsonToken.VALUE_NULL) {
            return null;
        }
        if (token == JsonToken.VALUE_STRING) {
            return AuthConfigService.parseDomains(parser.getValueAsString());
        }
        if (token == JsonToken.START_ARRAY) {
            List<String> raw = new ArrayList<>();
            while (parser.nextToken() != JsonToken.END_ARRAY) {
                if (parser.currentToken() == JsonToken.VALUE_STRING) {
                    Arrays.stream(parser.getValueAsString().split(","))
                            .map(AuthConfigService::normalize)
                            .filter(domain -> !domain.isEmpty())
                            .forEach(raw::add);
                } else if (parser.currentToken() != JsonToken.VALUE_NULL) {
                    context.reportInputMismatch(List.class, "邮箱域名列表项必须为字符串");
                    return List.of();
                }
            }
            return raw.stream().distinct().toList();
        }
        context.reportInputMismatch(List.class, "邮箱域名配置必须为字符串或字符串数组");
        return List.of();
    }
}
