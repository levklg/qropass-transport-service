package com.qropass.transport.schedulepublication;

import java.util.UUID;

/**
 * Только граница доверия: внешний проверенный механизм предоставляет identity.
 * В B-02 нет ни реализации авторизации источника, ни permissive fallback.
 * В production бин намеренно не зарегистрирован.
 */
@FunctionalInterface
public interface TrustedScheduleAuthority {
    /** При отсутствии реально проверенной identity обязан отказать, не создавать её из запроса. */
    VerifiedScope requireVerifiedScope();

    /** Доверенная идентичность источника, tenant и планового перевозчика. */
    record VerifiedScope(UUID tenantId, String sourceNamespace, UUID carrierLegalEntityId) {
        public VerifiedScope {
            if (tenantId == null || carrierLegalEntityId == null || sourceNamespace == null
                    || !sourceNamespace.matches("[A-Za-z0-9._-]{1,64}")) {
                throw new SecurityException("Отсутствует проверенная идентичность источника");
            }
        }
    }
}
