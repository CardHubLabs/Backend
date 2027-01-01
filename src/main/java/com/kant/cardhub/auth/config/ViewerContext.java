package com.kant.cardhub.auth.config;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@RequiredArgsConstructor
public class ViewerContext {
    private final JdbcTemplate db;
    private final PlatformTransactionManager manager;

    public void apply(UUID user,HttpServletRequest req,HttpServletResponse res,FilterChain chain)
            throws ServletException, IOException {
        if (!"GET".equals(req.getMethod()) || !req.getRequestURI().matches(
                "/api/v1/(listings|market|catalog|search|cards|certs|sellers|shops|games|bids|reviews|users/me/(following|cart|favorites))(/.*)?")) {
            chain.doFilter(req,res);
            return;
        }
        res.setHeader("Cache-Control","private, no-store");
        var transaction = new TransactionTemplate(manager);
        try {
            transaction.executeWithoutResult(status -> {
                db.queryForObject("select set_config('foil.viewer',?,true)",String.class,user.toString());
                try {
                    chain.doFilter(req,res);
                    if (res.getStatus()>=400) status.setRollbackOnly();
                } catch (IOException | ServletException e) {
                    throw new RequestFailure(e);
                }
            });
        } catch (RequestFailure e) {
            if (e.getCause() instanceof IOException io) throw io;
            throw (ServletException)e.getCause();
        }
    }
    private static final class RequestFailure extends RuntimeException {
        RequestFailure(Exception cause) { super(cause); }
    }
}
