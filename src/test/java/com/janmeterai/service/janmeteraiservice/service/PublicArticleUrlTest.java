package com.janmeterai.service.janmeteraiservice.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertThrows;

class PublicArticleUrlTest {
    @Test void rejectsLocalAndPrivateTargets() {
        for (String value : new String[]{"http://127.0.0.1/a", "http://10.0.0.1/a", "http://192.168.1.2/a", "file:///tmp/a"}) {
            assertThrows(IllegalArgumentException.class, () -> PublicArticleUrl.validate(value));
        }
    }

    @Test void rejectsCredentialsAndNonStandardPorts() {
        assertThrows(IllegalArgumentException.class, () -> PublicArticleUrl.validate("https://user@example.com/a"));
        assertThrows(IllegalArgumentException.class, () -> PublicArticleUrl.validate("https://example.com:8443/a"));
    }
}
