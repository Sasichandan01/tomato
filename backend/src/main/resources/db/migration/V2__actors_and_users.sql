CREATE TABLE users (
    id            UUID         PRIMARY KEY,
    role          VARCHAR(20)  NOT NULL,
    email         VARCHAR(255) NOT NULL UNIQUE,
    name          VARCHAR(120) NOT NULL,
    password_hash VARCHAR(255) NOT NULL,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_users_role CHECK (role IN ('CUSTOMER', 'RESTAURANT', 'RIDER', 'ADMIN'))
);

CREATE TABLE restaurants (
    id   UUID             PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    name VARCHAR(120)     NOT NULL,
    lat  DOUBLE PRECISION NOT NULL,
    lng  DOUBLE PRECISION NOT NULL,
    CONSTRAINT chk_restaurants_lat CHECK (lat BETWEEN -90 AND 90),
    CONSTRAINT chk_restaurants_lng CHECK (lng BETWEEN -180 AND 180)
);

CREATE TABLE riders (
    id         UUID        PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    capacity   INTEGER     NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_riders_capacity CHECK (capacity >= 1)
);
