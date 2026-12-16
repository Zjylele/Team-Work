package com.teamwork.backend.agent;

import java.util.List;

/** Only untrusted display values. Real identifiers are chosen in the existing batch editor. */
public record BatchProposal(String project, String name, String visibility, List<Action> actions) {
    public record Action(String type, String member, String stage, String title, String due, String task) {}
}
