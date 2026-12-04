package com.pagelens.core.instagram;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ApiCatalogTest {

    @Test
    void everyEntryIsComplete() {
        ApiCatalog.File file = ApiCatalog.load();
        assertThat(file.apiVersion()).startsWith("v");
        assertThat(file.endpoints()).isNotEmpty().allSatisfy(e -> {
            assertThat(e.method()).isIn("GET", "POST", "DELETE");
            assertThat(e.status()).isIn("USED", "AVAILABLE");
            assertThat(e.login()).isIn("BOTH", "FACEBOOK", "INSTAGRAM");
            assertThat(e.group()).isNotBlank();
            assertThat(e.summary()).isNotBlank();
            assertThat(e.docs()).isNotBlank();
            // used endpoints are matched to api_call_log; available ones have no calls to match
            if ("USED".equals(e.status())) {
                assertThat(e.logPath()).as(e.path()).startsWith("/");
                assertThat(e.usedBy()).as(e.path()).isNotBlank();
            } else {
                assertThat(e.logPath()).as(e.path()).isNull();
            }
        });
    }

    @Test
    void methodAndPathAreUniquePerLoginSetup() {
        var seen = new java.util.HashSet<String>();
        for (var e : ApiCatalog.load().endpoints()) {
            assertThat(seen.add(e.method() + " " + e.path() + " " + e.login())).as(e.path()).isTrue();
        }
        assertThat(seen).hasSizeGreaterThan(30);
    }
}
