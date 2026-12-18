package com.iotmining.services.dms.services;

import com.iotmining.common.data.devices.DeviceState;
import com.iotmining.services.dms.client.DeviceProfileClient;
import com.iotmining.services.dms.model.Customer;
import com.iotmining.services.dms.model.Device;
import com.iotmining.services.dms.repository.CameraStreamingRepository;
import com.iotmining.services.dms.repository.CustomerRepository;
import com.iotmining.services.dms.repository.DeviceRepository;
import com.iotmining.services.dms.exceptions.DeviceConflictException;
import com.iotmining.services.dms.exceptions.DeviceNotFoundException;
import com.iotmining.services.dms.security.Caller;
import com.iotmining.services.dms.services.DeviceIdentityService;
import com.iotmining.services.dms.support.TestDataFactory;
import feign.FeignException;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class DeviceServiceTest {

    @Mock private DeviceRepository deviceRepository;
    @Mock private CustomerRepository customerRepository;
    @Mock private DeviceIdentityService identityService;
    @Mock private CameraStreamingRepository cameraRepository;
    @Mock private DeviceProfileClient deviceProfileClient;
    @Mock private HardwareIdCache ingestionCache;
    @Mock private EntityManager entityManager;

    private DeviceService service;

    @BeforeEach
    void setUp() {
        service = new DeviceService(deviceRepository, customerRepository, identityService, cameraRepository, ingestionCache, entityManager, deviceProfileClient);
    }

    // =====================================================================
    // saveDevice
    // =====================================================================

    @Test
    void saveDeviceAppliesDefaults() {
        Device device = TestDataFactory.device();
        device.setState(null);
        device.setAccessToken(null);
        when(deviceRepository.save(any(Device.class))).thenAnswer(inv -> inv.getArgument(0));

        Device saved = service.saveDevice(device, OWNER);

        assertThat(saved.getState()).isEqualTo(DeviceState.IDLE);
        assertThat(saved.getAccessToken()).hasSize(16).matches("[A-Za-z0-9]+");
    }

    @Test
    void saveDeviceKeepsExplicitValues() {
        Device device = TestDataFactory.device();
        device.setState(DeviceState.ON);
        when(deviceRepository.save(any(Device.class))).thenAnswer(inv -> inv.getArgument(0));

        Device saved = service.saveDevice(device, OWNER);

        assertThat(saved.getState()).isEqualTo(DeviceState.ON);
        assertThat(saved.getAccessToken()).isEqualTo("token-abc123");
    }

    @Test
    void saveDeviceValidatesProfileWhenPresent() {
        Device device = TestDataFactory.device();
        device.setDeviceProfileId(TestDataFactory.PROFILE_ID);
        when(deviceProfileClient.validateProfile(TestDataFactory.PROFILE_ID)).thenReturn(ResponseEntity.ok().build());
        when(deviceRepository.save(any(Device.class))).thenAnswer(inv -> inv.getArgument(0));

        service.saveDevice(device, OWNER);

        verify(deviceProfileClient).validateProfile(TestDataFactory.PROFILE_ID);
    }

    @Test
    void unknownProfileIsRejectedAsBadRequest() {
        Device device = TestDataFactory.device();
        device.setDeviceProfileId(TestDataFactory.PROFILE_ID);
        when(deviceProfileClient.validateProfile(any())).thenThrow(mock(FeignException.NotFound.class));

        assertThatThrownBy(() -> service.saveDevice(device, OWNER))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("does not exist");
    }

    @Test
    void forbiddenProfileAccessBecomesSecurityException() {
        Device device = TestDataFactory.device();
        device.setDeviceProfileId(TestDataFactory.PROFILE_ID);
        when(deviceProfileClient.validateProfile(any())).thenThrow(mock(FeignException.Forbidden.class));

        assertThatThrownBy(() -> service.saveDevice(device, OWNER))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    void profileServiceOutageBecomesIllegalState() {
        Device device = TestDataFactory.device();
        device.setDeviceProfileId(TestDataFactory.PROFILE_ID);
        when(deviceProfileClient.validateProfile(any())).thenThrow(new RuntimeException("connection refused"));

        assertThatThrownBy(() -> service.saveDevice(device, OWNER))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Device Profile Service");
    }

    // =====================================================================
    // updateDevice
    // =====================================================================

    private static final Caller OWNER = new Caller(TestDataFactory.TENANT_ID, UUID.randomUUID(), false);

    /** The device row as locked: its tenant now, and the device. */
    private void locked(Device device) {
        when(deviceRepository.lockTenantId(device.getDeviceId())).thenReturn(Optional.of(device.getTenantId()));
        when(deviceRepository.findById(device.getDeviceId())).thenReturn(Optional.of(device));
    }

    @Test
    void updateDeviceCopiesEditableFieldsIncludingLocation() {
        Device existing = TestDataFactory.device();
        locked(existing);
        when(deviceRepository.save(any(Device.class))).thenAnswer(inv -> inv.getArgument(0));

        Device details = TestDataFactory.device();
        details.setDeviceName("renamed");
        details.setLocation("plant-7/hall-2"); // regression: location was silently dropped before
        details.setAttributes(Map.of("fw", "2.0"));
        details.setPublic(true);

        Device updated = service.updateDevice(TestDataFactory.DEVICE_ID, details, OWNER);

        // Read again after the lock: a copy loaded before it may be older.
        InOrder order = inOrder(deviceRepository, entityManager);
        order.verify(deviceRepository).lockTenantId(TestDataFactory.DEVICE_ID);
        order.verify(entityManager).refresh(existing);
        order.verify(deviceRepository).save(existing);
        assertThat(updated.getDeviceName()).isEqualTo("renamed");
        assertThat(updated.getLocation()).isEqualTo("plant-7/hall-2");
        assertThat(updated.getAttributes()).containsEntry("fw", "2.0");
        assertThat(updated.isPublic()).isTrue();
    }

    @Test
    void updateMissingDeviceReturnsNull() {
        when(deviceRepository.lockTenantId(any())).thenReturn(Optional.empty());
        assertThat(service.updateDevice(UUID.randomUUID(), TestDataFactory.device(), OWNER)).isNull();
    }

    @Test
    void anotherTenantsDeviceIsNotUpdatedAndLooksMissing() {
        Device device = TestDataFactory.device();
        when(deviceRepository.lockTenantId(TestDataFactory.DEVICE_ID)).thenReturn(Optional.of(UUID.randomUUID()));

        assertThatThrownBy(() -> service.updateDevice(TestDataFactory.DEVICE_ID, device, OWNER))
                .isInstanceOf(DeviceNotFoundException.class);
        assertThatThrownBy(() -> service.updateDeviceState(TestDataFactory.DEVICE_ID, DeviceState.ON, OWNER))
                .isInstanceOf(DeviceNotFoundException.class);
        verify(deviceRepository, never()).save(any());
    }

    @Test
    void aSuperAdminUpdatesTheDeviceOfAnyTenant() {
        Device device = TestDataFactory.device();
        device.setTenantId(UUID.randomUUID());
        locked(device);
        when(deviceRepository.save(any(Device.class))).thenAnswer(inv -> inv.getArgument(0));

        assertThat(service.updateDeviceState(TestDataFactory.DEVICE_ID, DeviceState.ON, new Caller(null, null, true))
                .getState()).isEqualTo(DeviceState.ON);
    }

    @Test
    void updateValidatesProfileOnlyWhenChanged() {
        Device existing = TestDataFactory.device();
        existing.setDeviceProfileId(TestDataFactory.PROFILE_ID);
        locked(existing);
        when(deviceRepository.save(any(Device.class))).thenAnswer(inv -> inv.getArgument(0));

        Device sameProfile = TestDataFactory.device();
        sameProfile.setDeviceProfileId(TestDataFactory.PROFILE_ID);
        service.updateDevice(TestDataFactory.DEVICE_ID, sameProfile, OWNER);
        verify(deviceProfileClient, never()).validateProfile(any());

        UUID newProfile = UUID.randomUUID();
        Device changedProfile = TestDataFactory.device();
        changedProfile.setDeviceProfileId(newProfile);
        when(deviceProfileClient.validateProfile(newProfile)).thenReturn(ResponseEntity.ok().build());
        service.updateDevice(TestDataFactory.DEVICE_ID, changedProfile, OWNER);
        verify(deviceProfileClient).validateProfile(newProfile);
    }

    // =====================================================================
    // state & delete
    // =====================================================================

    @Test
    void updateDeviceStatePersistsNewState() {
        Device device = TestDataFactory.device();
        locked(device);
        when(deviceRepository.save(any(Device.class))).thenAnswer(inv -> inv.getArgument(0));

        Device updated = service.updateDeviceState(TestDataFactory.DEVICE_ID, DeviceState.ON, OWNER);

        assertThat(updated.getState()).isEqualTo(DeviceState.ON);
    }

    @Test
    void updateStateOnMissingDeviceReturnsNull() {
        when(deviceRepository.lockTenantId(any())).thenReturn(Optional.empty());
        assertThat(service.updateDeviceState(UUID.randomUUID(), DeviceState.OFF, OWNER)).isNull();
    }

    @Test
    void deleteDeviceCleansDependentRowsBeforeTheDevice() {
        locked(TestDataFactory.device());

        assertThat(service.deleteDevice(TestDataFactory.DEVICE_ID, OWNER)).isTrue();

        // The owner is checked on the locked row; these rows hold an FK to the device.
        InOrder order = inOrder(identityService, cameraRepository, deviceRepository);
        order.verify(deviceRepository).lockTenantId(TestDataFactory.DEVICE_ID);
        order.verify(identityService).deleteAllMappingsForDevice(TestDataFactory.DEVICE_ID);
        order.verify(cameraRepository).deleteByDeviceId(TestDataFactory.DEVICE_ID);
        order.verify(deviceRepository).deleteById(TestDataFactory.DEVICE_ID);
        verify(ingestionCache).evictDeviceAfterCommit(TestDataFactory.DEVICE_ID);
    }

    @Test
    void anotherTenantsDeviceIsNotDeletedAndLooksMissing() {
        when(deviceRepository.lockTenantId(TestDataFactory.DEVICE_ID)).thenReturn(Optional.of(UUID.randomUUID()));

        assertThatThrownBy(() -> service.deleteDevice(TestDataFactory.DEVICE_ID, OWNER))
                .isInstanceOf(DeviceNotFoundException.class);
        verifyNoInteractions(identityService, cameraRepository, ingestionCache);
        verify(deviceRepository, never()).deleteById(any());
    }

    @Test
    void deletingAMissingDeviceChangesNothing() {
        when(deviceRepository.lockTenantId(any())).thenReturn(Optional.empty());

        assertThat(service.deleteDevice(UUID.randomUUID(), OWNER)).isFalse();
        verifyNoInteractions(identityService, cameraRepository, ingestionCache);
        verify(deviceRepository, never()).deleteById(any());
    }

    @Test
    void aSuperAdminDeletesTheDeviceOfAnyTenant() {
        Device device = TestDataFactory.device();
        device.setTenantId(UUID.randomUUID());
        locked(device);

        assertThat(service.deleteDevice(TestDataFactory.DEVICE_ID, new Caller(null, null, true))).isTrue();
        verify(deviceRepository).deleteById(TestDataFactory.DEVICE_ID);
    }

    // =====================================================================
    // new access token
    // =====================================================================

    @Test
    void rotatingChangesOnlyTheTokenOfTheDeviceAsItIsNow() {
        Device device = TestDataFactory.device();
        device.setDeviceProfileId(TestDataFactory.PROFILE_ID);
        locked(device);
        when(deviceRepository.save(any(Device.class))).thenAnswer(inv -> inv.getArgument(0));

        String token = service.rotateToken(TestDataFactory.DEVICE_ID, OWNER).orElseThrow();

        assertThat(token).hasSize(16).matches("[A-Za-z0-9]+").isNotEqualTo("token-abc123");
        assertThat(device.getAccessToken()).isEqualTo(token);
        assertThat(device.getTenantId()).isEqualTo(TestDataFactory.TENANT_ID);
        InOrder order = inOrder(deviceRepository, entityManager);
        order.verify(deviceRepository).lockTenantId(TestDataFactory.DEVICE_ID);
        order.verify(entityManager).refresh(device);
        order.verify(deviceRepository).save(device);
        verifyNoInteractions(identityService, cameraRepository, ingestionCache, deviceProfileClient);
    }

    @Test
    void anotherTenantsTokenIsNotRotated() {
        when(deviceRepository.lockTenantId(TestDataFactory.DEVICE_ID)).thenReturn(Optional.of(UUID.randomUUID()));

        assertThatThrownBy(() -> service.rotateToken(TestDataFactory.DEVICE_ID, OWNER))
                .isInstanceOf(DeviceNotFoundException.class);
        verify(deviceRepository, never()).save(any());
    }

    @Test
    void aMissingDeviceGetsNoToken() {
        when(deviceRepository.lockTenantId(any())).thenReturn(Optional.empty());

        assertThat(service.rotateToken(UUID.randomUUID(), OWNER)).isEmpty();
        verify(deviceRepository, never()).save(any());
    }

    // =====================================================================
    // saving an existing device
    // =====================================================================

    @Test
    void theOwnerReplacesItsOwnDevice() {
        when(deviceRepository.lockTenantId(TestDataFactory.DEVICE_ID)).thenReturn(Optional.of(TestDataFactory.TENANT_ID));
        when(deviceRepository.save(any(Device.class))).thenAnswer(inv -> inv.getArgument(0));

        assertThat(service.saveDevice(TestDataFactory.device(), OWNER).getTenantId())
                .isEqualTo(TestDataFactory.TENANT_ID);
        verifyNoInteractions(identityService, ingestionCache);
    }

    @Test
    void savingADeviceThatIsNowAnotherTenantsIsRefusedAsMissing() {
        when(deviceRepository.lockTenantId(TestDataFactory.DEVICE_ID)).thenReturn(Optional.of(UUID.randomUUID()));

        assertThatThrownBy(() -> service.saveDevice(TestDataFactory.device(), OWNER))
                .isInstanceOf(DeviceNotFoundException.class);
        verify(deviceRepository, never()).save(any());
        verifyNoInteractions(identityService, ingestionCache);
    }

    @Test
    void onlyASuperAdminMovesADevice() {
        Device device = TestDataFactory.device();
        device.setTenantId(UUID.randomUUID());
        when(deviceRepository.lockTenantId(TestDataFactory.DEVICE_ID)).thenReturn(Optional.of(TestDataFactory.TENANT_ID));

        assertThatThrownBy(() -> service.saveDevice(device, OWNER))
                .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
        verify(deviceRepository, never()).save(any());
        verifyNoInteractions(identityService, ingestionCache);
    }

    @Test
    void aSuperAdminMovesADeviceWithItsMappings() {
        UUID newTenant = UUID.randomUUID();
        Device device = TestDataFactory.device();
        device.setTenantId(newTenant);
        when(deviceRepository.lockTenantId(TestDataFactory.DEVICE_ID)).thenReturn(Optional.of(TestDataFactory.TENANT_ID));
        when(deviceRepository.save(any(Device.class))).thenAnswer(inv -> inv.getArgument(0));

        assertThat(service.saveDevice(device, new Caller(null, null, true)).getTenantId()).isEqualTo(newTenant);
        verify(identityService).changeTenant(TestDataFactory.DEVICE_ID, newTenant);
        verify(ingestionCache).evictDeviceAfterCommit(TestDataFactory.DEVICE_ID);
    }

    @Test
    void aDeviceWithStreamingSettingsIsNotMoved() {
        Device device = TestDataFactory.device();
        device.setTenantId(UUID.randomUUID());
        when(deviceRepository.lockTenantId(TestDataFactory.DEVICE_ID)).thenReturn(Optional.of(TestDataFactory.TENANT_ID));
        when(cameraRepository.existsById(TestDataFactory.DEVICE_ID)).thenReturn(true);

        assertThatThrownBy(() -> service.saveDevice(device, new Caller(null, null, true)))
                .isInstanceOf(DeviceConflictException.class);
        verify(deviceRepository, never()).save(any());
        verifyNoInteractions(identityService, ingestionCache);
    }

    // =====================================================================
    // profile-joined listings
    // =====================================================================

    @Test
    void getDevicesWithProfilesMergesBatchProfileLookup() {
        Device withProfile = TestDataFactory.device();
        withProfile.setDeviceProfileId(TestDataFactory.PROFILE_ID);
        Device withoutProfile = TestDataFactory.device();
        withoutProfile.setDeviceId(UUID.randomUUID());
        withoutProfile.setDeviceProfileId(null);

        Pageable pageable = PageRequest.of(0, 10);
        when(deviceRepository.findByTenantId(TestDataFactory.TENANT_ID, pageable))
                .thenReturn(new PageImpl<>(List.of(withProfile, withoutProfile), pageable, 2));
        when(deviceProfileClient.fetchBatchResolvedProfiles(List.of(TestDataFactory.PROFILE_ID)))
                .thenReturn(Map.of(TestDataFactory.PROFILE_ID, Map.of("name", "thermo-profile")));

        Page<Map<String, Object>> page = service.getDevicesWithProfiles(TestDataFactory.TENANT_ID, pageable);

        assertThat(page.getContent()).hasSize(2);
        assertThat(page.getContent().get(0)).containsKey("profile");
        assertThat(page.getContent().get(1)).doesNotContainKey("profile");
    }

    @Test
    void profileServiceFailureStillReturnsDevices() {
        Device device = TestDataFactory.device();
        device.setDeviceProfileId(TestDataFactory.PROFILE_ID);
        Pageable pageable = PageRequest.of(0, 10);
        when(deviceRepository.findByTenantId(TestDataFactory.TENANT_ID, pageable))
                .thenReturn(new PageImpl<>(List.of(device), pageable, 1));
        when(deviceProfileClient.fetchBatchResolvedProfiles(any())).thenThrow(new RuntimeException("down"));

        Page<Map<String, Object>> page = service.getDevicesWithProfiles(TestDataFactory.TENANT_ID, pageable);

        assertThat(page.getContent()).hasSize(1);
        assertThat(page.getContent().get(0)).containsKey("device").doesNotContainKey("profile");
    }

    // =====================================================================
    // assignment
    // =====================================================================

    @Test
    void assignPrimaryOwnerRejectsForeignTenant() {
        when(deviceRepository.lockTenantId(TestDataFactory.DEVICE_ID)).thenReturn(Optional.of(TestDataFactory.TENANT_ID));

        assertThatThrownBy(() -> service.assignPrimaryOwner(
                TestDataFactory.DEVICE_ID, TestDataFactory.CUSTOMER_ID, UUID.randomUUID()))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.addSharedCustomer(TestDataFactory.DEVICE_ID, "u", UUID.randomUUID()))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.removeSharedCustomer(TestDataFactory.DEVICE_ID, "u", UUID.randomUUID()))
                .isInstanceOf(SecurityException.class);
        verify(deviceRepository, never()).save(any());
    }

    @Test
    void assignPrimaryOwnerSetsCustomerReference() {
        Device device = TestDataFactory.device();
        Customer customer = TestDataFactory.customer();
        locked(device);
        when(customerRepository.getReferenceById(TestDataFactory.CUSTOMER_ID)).thenReturn(customer);
        when(deviceRepository.save(any(Device.class))).thenAnswer(inv -> inv.getArgument(0));

        Device updated = service.assignPrimaryOwner(
                TestDataFactory.DEVICE_ID, TestDataFactory.CUSTOMER_ID, TestDataFactory.TENANT_ID);

        assertThat(updated.getCustomer()).isSameAs(customer);
        // Checked and changed as the device is now, under the lock.
        InOrder order = inOrder(deviceRepository, entityManager);
        order.verify(deviceRepository).lockTenantId(TestDataFactory.DEVICE_ID);
        order.verify(entityManager).refresh(device);
        order.verify(deviceRepository).save(device);
    }

    @Test
    void sharedCustomersCanBeAddedAndRemoved() {
        Device device = TestDataFactory.device();
        locked(device);
        when(deviceRepository.save(any(Device.class))).thenAnswer(inv -> inv.getArgument(0));

        service.addSharedCustomer(TestDataFactory.DEVICE_ID, "user-9", TestDataFactory.TENANT_ID);
        assertThat(device.getAssignedCustomers()).contains("user-9");

        service.removeSharedCustomer(TestDataFactory.DEVICE_ID, "user-9", TestDataFactory.TENANT_ID);
        assertThat(device.getAssignedCustomers()).doesNotContain("user-9");
    }

    @Test
    void assignmentOnMissingDeviceIsBadRequest() {
        when(deviceRepository.lockTenantId(any())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.addSharedCustomer(UUID.randomUUID(), "u", TestDataFactory.TENANT_ID))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
