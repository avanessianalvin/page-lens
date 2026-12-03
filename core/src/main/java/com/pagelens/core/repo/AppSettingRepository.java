package com.pagelens.core.repo;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Owner settings changed from the dashboard ({@code app_setting}); they override yml defaults. */
@Repository
public class AppSettingRepository {

    private final JdbcClient jdbc;

    public AppSettingRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** All settings whose key starts with {@code prefix}. */
    public Map<String, String> withPrefix(String prefix) {
        Map<String, String> out = new LinkedHashMap<>();
        jdbc.sql("SELECT setting_key, setting_value FROM app_setting WHERE setting_key LIKE :p ORDER BY setting_key")
                .param("p", prefix + "%")
                .query((rs, n) -> out.put(rs.getString(1), rs.getString(2))).list();
        return out;
    }

    public void put(String key, String value) {
        jdbc.sql("""
                        INSERT INTO app_setting (setting_key, setting_value) VALUES (:k, :v)
                        ON CONFLICT (setting_key) DO UPDATE SET setting_value = EXCLUDED.setting_value,
                                                                updated_at = CURRENT_TIMESTAMP
                        """)
                .param("k", key).param("v", value).update();
    }

    public void delete(String key) {
        jdbc.sql("DELETE FROM app_setting WHERE setting_key = :k").param("k", key).update();
    }
}
