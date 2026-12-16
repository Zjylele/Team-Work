package com.teamwork.backend.agent;

record ModelTarget(String protocol, String baseUrl, String model, String apiKey, int timeoutSeconds) {
    @Override public String toString() { return "ModelTarget[" + protocol + "]"; }
}
