package com.qropass.transport.schedulepublication;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;

/** Независимая граница чтения. Реальная аутентификация и регистрация бина вне B-05. */
@FunctionalInterface
public interface TrustedScheduleReadAuthority {
    /** Провайдер обязан получить проверенный контекст независимо от клиентских селекторов. */
    ReaderScope requireVerifiedReader();

    enum Operation { DISCOVER, SELECT }

    /** Явное разрешение на конкретную область и направление; универсальных разрешений нет. */
    record Grant(UUID tenantId,String sourceNamespace,UUID carrierId,UUID routeId,UUID directionId) {}

    /** Срок и статус выдаются доверенным провайдером, а не формируются сервисом из часов. */
    record ReaderScope(boolean verified,boolean revoked,Instant validFrom,Instant validUntil,
                       Set<Operation> operations,Set<Grant> grants) {
        public ReaderScope {
            if(operations!=null) operations=Set.copyOf(operations);
            if(grants!=null) grants=Set.copyOf(grants);
        }
    }
}
