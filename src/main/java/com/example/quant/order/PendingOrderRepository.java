package com.example.quant.order;

import java.util.Collection;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PendingOrderRepository extends JpaRepository<PendingOrderEntity, String> {
    List<PendingOrderEntity> findByStatusIn(Collection<String> statuses);
    List<PendingOrderEntity> findByUserNameAndStatusIn(String userName, Collection<String> statuses);

    List<PendingOrderEntity> findByUserNameAndExchangeModeInAndStatusNotIn(
            String userName, Collection<String> modes, Collection<String> excluded);
}
