package com.acme.facility.model;

/** Operational status shared by rooms and equipment. Only ACTIVE resources can be booked. */
public enum ResourceStatus {
    ACTIVE,
    UNDER_MAINTENANCE,
    RETIRED
}
