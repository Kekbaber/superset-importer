package com.company.supersetimporter.model;

import java.util.ArrayList;
import java.util.List;

/** JSON request body for {@code POST /api/archives/compare}. */
public class CompareRequest {
    public String baseUrl;
    public String username;
    public String password;
    public String profile;
    public List<ImportRequest.ArchiveSpec> archives = new ArrayList<>();
}
