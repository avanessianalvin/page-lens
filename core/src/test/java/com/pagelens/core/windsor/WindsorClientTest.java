package com.pagelens.core.windsor;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** Which Windsor error texts count as a rejected key (that aborts the whole sync run). */
class WindsorClientTest {

    static boolean rejected(String error) {
        return WindsorClient.KEY_REJECTED.matcher(error).find();
    }

    @Test
    void keyErrorsAbortTheRun() {
        assertThat(rejected("Not authorized")).isTrue();
        assertThat(rejected("Unauthorized")).isTrue();
        assertThat(rejected("Invalid API key")).isTrue();
        assertThat(rejected("invalid api_key")).isTrue();
        assertThat(rejected("API key is invalid")).isTrue();
        assertThat(rejected("api key expired")).isTrue();
    }

    @Test
    void perFieldOrPlanErrorsDoNot() {
        assertThat(rejected("Field media_reposts is not available for your api key plan")).isFalse();
        assertThat(rejected("Your API key has reached the monthly row limit")).isFalse();
        assertThat(rejected("unexpected fields")).isFalse();
    }
}
