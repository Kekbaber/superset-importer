package com.company.supersetimporter.model;

import com.fasterxml.jackson.annotation.JsonProperty;

public class Profile {

    private String name;
    private String baseUrl;
    private String username;

    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private String password;

    public Profile() {
    }

    public Profile(String name, String baseUrl, String username, String password) {
        this.name = name;
        this.baseUrl = baseUrl;
        this.username = username;
        this.password = password;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public String getUsername() {
        return username;
    }

    public void setUsername(String username) {
        this.username = username;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }
}
