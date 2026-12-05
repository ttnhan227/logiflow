package com.logiflow.server.repositories.registration;

import com.logiflow.server.models.RegistrationRequest;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface RegistrationRequestRepository extends JpaRepository<RegistrationRequest, Integer> {
    @Override
    @EntityGraph(attributePaths = "role")
    List<RegistrationRequest> findAll();

    @Override
    @EntityGraph(attributePaths = "role")
    Optional<RegistrationRequest> findById(Integer id);

    @EntityGraph(attributePaths = "role")
    List<RegistrationRequest> findByStatus(RegistrationRequest.RequestStatus status);

    Optional<RegistrationRequest> findByEmail(String email);
}
