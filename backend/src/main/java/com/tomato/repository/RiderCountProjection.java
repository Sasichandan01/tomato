package com.tomato.repository;

import java.util.UUID;

public interface RiderCountProjection {
    UUID getRiderId();
    long getCount();
}
