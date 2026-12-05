package com.logiflow.server.controllers.admin;

import com.logiflow.server.models.RegistrationRequest;
import com.logiflow.server.models.Role;
import com.logiflow.server.models.User;
import com.logiflow.server.repositories.registration.RegistrationRequestRepository;
import com.logiflow.server.repositories.role.RoleRepository;
import com.logiflow.server.repositories.user.UserRepository;
import com.logiflow.server.utils.JwtUtils;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDateTime;
import java.util.UUID;

import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc // Spring Security filter chain intentionally enabled
class AdminRegistrationRequestIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtUtils jwtUtils;

    @Autowired
    private RoleRepository roleRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private RegistrationRequestRepository registrationRequestRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    private Role ensureRole(String roleName) {
        return roleRepository.findByRoleName(roleName).orElseGet(() -> {
            Role role = new Role();
            role.setRoleName(roleName);
            role.setDescription(roleName);
            return roleRepository.save(role);
        });
    }

    private User createUser(String username, String roleName) {
        Role role = ensureRole(roleName);
        User user = new User();
        user.setUsername(username);
        user.setEmail(username + "@example.com");
        user.setPasswordHash(passwordEncoder.encode("Pass123!"));
        user.setFullName(username);
        user.setRole(role);
        user.setIsActive(true);
        return userRepository.save(user);
    }

    @Test
    void adminCanFetchRegistrationRequestsWithRoleInitializedAndCustomerIsForbidden() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        User admin = createUser("reg_admin_" + suffix, "ADMIN");
        User customer = createUser("reg_cust_" + suffix, "CUSTOMER");
        Role driverRole = ensureRole("DRIVER");

        RegistrationRequest req = new RegistrationRequest();
        req.setEmail("applicant_" + suffix + "@example.com");
        req.setFullName("Applicant " + suffix);
        req.setPhone("+84-901-000-999");
        req.setRole(driverRole);
        req.setStatus(RegistrationRequest.RequestStatus.PENDING);
        req.setCreatedAt(LocalDateTime.now());
        RegistrationRequest saved = registrationRequestRepository.save(req);

        String adminToken = jwtUtils.generateToken(admin.getUsername(), "ADMIN");
        String customerToken = jwtUtils.generateToken(customer.getUsername(), "CUSTOMER");

        // Regression test: under spring.jpa.open-in-view=false, Role must be eagerly fetched to avoid 500 LazyInitializationException
        mockMvc.perform(get("/api/admin/registration-requests")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[*].email", hasItem(saved.getEmail())))
                .andExpect(jsonPath("$[?(@.email == '" + saved.getEmail() + "')].role.roleName", hasItem("DRIVER")));

        mockMvc.perform(get("/api/admin/registration-requests/{id}", saved.getRequestId())
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value(saved.getEmail()))
                .andExpect(jsonPath("$.role.roleName").value("DRIVER"));

        // Non-admin must be denied by Spring Security
        mockMvc.perform(get("/api/admin/registration-requests")
                        .header("Authorization", "Bearer " + customerToken))
                .andExpect(status().isForbidden());
    }
}
