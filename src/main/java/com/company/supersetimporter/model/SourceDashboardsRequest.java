package com.company.supersetimporter.model;

/** JSON request body for {@code POST /api/source/dashboards}. */
public class SourceDashboardsRequest {
    public String baseUrl;
    public String username;
    public String password;
    public String profile;
    public String search;
    public int page = 1;
    public int pageSize = 50;
}
