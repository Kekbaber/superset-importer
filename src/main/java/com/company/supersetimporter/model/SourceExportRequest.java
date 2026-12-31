package com.company.supersetimporter.model;

/** JSON request body for {@code POST /api/source/export}. */
public class SourceExportRequest {
    public String baseUrl;
    public String username;
    public String password;
    public String profile;
    /** Numeric dashboard id on the source Superset. */
    public Long id;
}
