package com.iotmining.services.dms.security;

import com.iotmining.services.dms.model.Device;
import com.iotmining.services.dms.repository.DeviceRepository;
import com.iotmining.services.dms.support.TestDataFactory;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The list of readers must say the same as the access check. */
class DeviceReaderIdsTest {

    private static final UUID ASSIGNED = UUID.fromString("aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee");

    private final DeviceRepository devices = mock(DeviceRepository.class);
    private final DeviceSecurityEvaluator evaluator = new DeviceSecurityEvaluator(devices);

    private boolean canRead(Device device, UUID tenantId, UUID userId) {
        when(devices.findById(device.getDeviceId())).thenReturn(Optional.of(device));
        return evaluator.canAccessDevice(
                TestDataFactory.jwtAuth(tenantId.toString(), userId.toString(), false), device.getDeviceId());
    }

    @Test
    void listsTenantCustomerAndAssignedIdsOnce() {
        Device device = TestDataFactory.device();
        device.setCustomer(TestDataFactory.customer());
        device.getAssignedCustomers().add(ASSIGNED.toString());
        device.getAssignedCustomers().add(TestDataFactory.TENANT_ID.toString());

        assertThat(DeviceSecurityEvaluator.readerIds(device))
                .containsExactly(TestDataFactory.TENANT_ID, TestDataFactory.CUSTOMER_ID, ASSIGNED);

        UUID other = UUID.randomUUID();
        assertThat(canRead(device, TestDataFactory.TENANT_ID, other)).isTrue();
        assertThat(canRead(device, other, TestDataFactory.CUSTOMER_ID)).isTrue();
        assertThat(canRead(device, ASSIGNED, other)).isTrue();
        assertThat(canRead(device, other, ASSIGNED)).isTrue();
        assertThat(canRead(device, other, other)).isFalse();
    }

    @Test
    void leavesOutStoredTextThatGrantsNoAccess() {
        Device device = TestDataFactory.device();
        device.getAssignedCustomers().add("user-9");
        device.getAssignedCustomers().add("");
        device.getAssignedCustomers().add(ASSIGNED.toString().toUpperCase());

        assertThat(DeviceSecurityEvaluator.readerIds(device)).containsExactly(TestDataFactory.TENANT_ID);
        assertThat(canRead(device, ASSIGNED, UUID.randomUUID())).isFalse();
    }

    @Test
    void aPublicDeviceAddsNobody() {
        Device device = TestDataFactory.device();
        device.setPublic(true);

        assertThat(DeviceSecurityEvaluator.readerIds(device)).containsExactly(TestDataFactory.TENANT_ID);
        assertThat(canRead(device, UUID.randomUUID(), UUID.randomUUID())).isTrue();
    }
}
