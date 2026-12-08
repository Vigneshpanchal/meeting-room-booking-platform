package com.acme.facility.model;

import java.util.Objects;

/** An employee who can book resources and, depending on role, approve requests. */
public record Employee(String id,
                       String name,
                       String email,
                       String department,
                       Role role,
                       String managerId,
                       String office) {

    public Employee {
        Objects.requireNonNull(id);
        Objects.requireNonNull(name);
        Objects.requireNonNull(role);
    }

    @Override
    public String toString() {
        return name + " (" + id + ", " + role + ")";
    }
}
