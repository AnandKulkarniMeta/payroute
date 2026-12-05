package com.payroute.api.security;

import com.payroute.api.error.ProblemResponseWriter;
import com.payroute.intent.MerchantRepository;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http,
                                                   JwtService jwtService,
                                                   MerchantRepository merchantRepository,
                                                   ProblemResponseWriter problemWriter) throws Exception {
        DualAuthenticationFilter dualAuthFilter =
                new DualAuthenticationFilter(jwtService, merchantRepository, problemWriter);

        return http
                .csrf(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(
                                "/actuator/health",
                                "/actuator/info",
                                "/v3/api-docs/**",
                                "/swagger-ui/**",
                                "/swagger-ui.html"
                        ).permitAll()
                        .requestMatchers(HttpMethod.POST, "/v1/webhooks/*").permitAll()
                        .anyRequest().authenticated()
                )
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint((request, response, authException) ->
                                problemWriter.write(
                                        response,
                                        request,
                                        HttpStatus.UNAUTHORIZED,
                                        "authentication_required",
                                        "Valid Bearer JWT or X-API-Key authentication is required"
                                ))
                        .accessDeniedHandler((request, response, accessDeniedException) ->
                                problemWriter.write(
                                        response,
                                        request,
                                        HttpStatus.FORBIDDEN,
                                        "access_denied",
                                        "Caller role is not authorized for this operation"
                                ))
                )
                .addFilterBefore(dualAuthFilter, UsernamePasswordAuthenticationFilter.class)
                .build();
    }
}
