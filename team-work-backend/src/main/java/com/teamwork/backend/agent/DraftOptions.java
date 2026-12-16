package com.teamwork.backend.agent;

import java.util.List;

public record DraftOptions(List<Member> members, List<Template> templates) {
    public record Member(long id, String name) {}
    public record Template(long id, String name, List<String> stages) {}
}
