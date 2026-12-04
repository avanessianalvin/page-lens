package com.pagelens.web.api;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.pagelens.core.instagram.ApiCatalog;
import com.pagelens.core.instagram.ApiCatalog.MetaApiCatalog;

/** The Meta API page: endpoints PageLens calls (with their recent call counts) and those it could add. */
@RestController
@RequestMapping("/api")
public class MetaApiController {

    private final ApiCatalog catalog;

    public MetaApiController(ApiCatalog catalog) {
        this.catalog = catalog;
    }

    @GetMapping("/meta-api")
    public MetaApiCatalog metaApi() {
        return catalog.catalog();
    }
}
