package com.tomato.repository;

import com.tomato.entity.Rider;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface RiderRepository extends JpaRepository<Rider, UUID> {
}
