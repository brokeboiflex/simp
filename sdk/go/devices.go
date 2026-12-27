package simp

import (
	"context"
	"errors"
	"math"
	"strings"
)

func validateDeviceInt4(v int, field string) error {
	if v < 0 || v > math.MaxInt32 {
		return BadRequest(field + " must be a non-negative 32-bit integer")
	}
	return nil
}

func validateDeviceStringPtr(v *string, field string) error {
	if v != nil && !isValidTextString(*v) {
		return BadRequest(field + " contains invalid characters")
	}
	return nil
}

func validateDeviceOptionalString(v Optional[string], field string) error {
	if v.Set && v.Valid && !isValidTextString(v.Value) {
		return BadRequest(field + " contains invalid characters")
	}
	return nil
}

// RegisterDeviceInput is the payload of POST /devices.
type RegisterDeviceInput struct {
	Enabled        *bool   `json:"enabled,omitempty"`
	FcmToken       string  `json:"fcmToken"`
	Brand          *string `json:"brand,omitempty"`
	Manufacturer   *string `json:"manufacturer,omitempty"`
	Model          *string `json:"model,omitempty"`
	Serial         *string `json:"serial,omitempty"`
	BuildID        *string `json:"buildId,omitempty"`
	OS             *string `json:"os,omitempty"`
	OSVersion      *string `json:"osVersion,omitempty"`
	AppVersionName *string `json:"appVersionName,omitempty"`
	AppVersionCode *int    `json:"appVersionCode,omitempty"`
	SimCardCount   *int    `json:"simCardCount,omitempty"`
}

// UpdateDeviceInput is the payload of PATCH /devices/{id}.
// Optional fields distinguish omitted fields from explicit JSON null.
type UpdateDeviceInput struct {
	Enabled        *bool            `json:"enabled,omitempty"`
	FcmToken       Optional[string] `json:"fcmToken"`
	Brand          Optional[string] `json:"brand"`
	Manufacturer   Optional[string] `json:"manufacturer"`
	Model          Optional[string] `json:"model"`
	Serial         Optional[string] `json:"serial"`
	BuildID        Optional[string] `json:"buildId"`
	OS             Optional[string] `json:"os"`
	OSVersion      Optional[string] `json:"osVersion"`
	AppVersionName Optional[string] `json:"appVersionName"`
	AppVersionCode Optional[int]    `json:"appVersionCode"`
	SimCardCount   Optional[int]    `json:"simCardCount"`
}

// RegisterDevice registers a phone, returning the persisted Device and its one-time plain API key.
// Pass optional customApiKey material to deterministically supply the key (spec/auth.md#hashing).
func RegisterDevice(
	ctx context.Context,
	stores DeviceStore,
	input RegisterDeviceInput,
	customApiKey ...string,
) (*RegisteredDevice, error) {
	if strings.TrimSpace(input.FcmToken) == "" {
		return nil, BadRequest("fcmToken is required")
	}
	if !isValidTextString(input.FcmToken) {
		return nil, BadRequest("fcmToken contains invalid characters")
	}
	for _, f := range []struct {
		v *string
		n string
	}{
		{input.Brand, "brand"},
		{input.Manufacturer, "manufacturer"},
		{input.Model, "model"},
		{input.Serial, "serial"},
		{input.BuildID, "buildId"},
		{input.OS, "os"},
		{input.OSVersion, "osVersion"},
		{input.AppVersionName, "appVersionName"},
	} {
		if err := validateDeviceStringPtr(f.v, f.n); err != nil {
			return nil, err
		}
	}
	if input.AppVersionCode != nil {
		if err := validateDeviceInt4(*input.AppVersionCode, "appVersionCode"); err != nil {
			return nil, err
		}
	}
	if input.SimCardCount != nil {
		if err := validateDeviceInt4(*input.SimCardCount, "simCardCount"); err != nil {
			return nil, err
		}
	}
	var apiKey string
	if len(customApiKey) > 0 && customApiKey[0] != "" {
		apiKey = customApiKey[0]
	} else {
		var err error
		apiKey, err = GenerateApiKey()
		if err != nil {
			return nil, err
		}
	}
	if !IsValidApiKeyFormat(apiKey) {
		return nil, errors.New("A device key is sk_ and 24 bytes in base64url")
	}

	enabled := true
	if input.Enabled != nil {
		enabled = *input.Enabled
	}
	dev, err := stores.Create(ctx, NewDevice{
		Enabled:        enabled,
		FcmToken:       input.FcmToken,
		ApiKeyHash:     HashApiKey(apiKey),
		Brand:          input.Brand,
		Manufacturer:   input.Manufacturer,
		Model:          input.Model,
		Serial:         input.Serial,
		BuildID:        input.BuildID,
		OS:             input.OS,
		OSVersion:      input.OSVersion,
		AppVersionName: input.AppVersionName,
		AppVersionCode: input.AppVersionCode,
		SimCardCount:   input.SimCardCount,
	})
	if err != nil {
		return nil, err
	}
	return &RegisteredDevice{
		Device: *dev,
		ApiKey: apiKey,
	}, nil
}

func validateUpdateDeviceInput(deviceID string, input UpdateDeviceInput) error {
	if !IsUUID(deviceID) {
		return BadRequest("Invalid device id")
	}
	if input.FcmToken.Set && input.FcmToken.Valid {
		if strings.TrimSpace(input.FcmToken.Value) == "" {
			return BadRequest("fcmToken cannot be empty")
		}
		if !isValidTextString(input.FcmToken.Value) {
			return BadRequest("fcmToken contains invalid characters")
		}
	}
	for _, f := range []struct {
		v Optional[string]
		n string
	}{
		{input.Brand, "brand"},
		{input.Manufacturer, "manufacturer"},
		{input.Model, "model"},
		{input.Serial, "serial"},
		{input.BuildID, "buildId"},
		{input.OS, "os"},
		{input.OSVersion, "osVersion"},
		{input.AppVersionName, "appVersionName"},
	} {
		if err := validateDeviceOptionalString(f.v, f.n); err != nil {
			return err
		}
	}
	if input.AppVersionCode.Set && input.AppVersionCode.Valid {
		if err := validateDeviceInt4(input.AppVersionCode.Value, "appVersionCode"); err != nil {
			return err
		}
	}
	if input.SimCardCount.Set && input.SimCardCount.Valid {
		if err := validateDeviceInt4(input.SimCardCount.Value, "simCardCount"); err != nil {
			return err
		}
	}
	return nil
}

// UpdateDevice partially updates a Device. Attempting to re-enable a device whose
// API key was revoked returns 409 Conflict (spec/auth.md#revocation).
func UpdateDevice(
	ctx context.Context,
	stores DeviceStore,
	deviceID string,
	input UpdateDeviceInput,
) (*Device, error) {
	if err := validateUpdateDeviceInput(deviceID, input); err != nil {
		return nil, err
	}
	cid := CanonicalID(deviceID)
	if input.Enabled != nil && *input.Enabled {
		current, err := stores.GetByID(ctx, cid)
		if err != nil {
			return nil, err
		}
		if current == nil {
			return nil, NotFound("Device not found")
		}
		if current.ApiKeyHash == nil || *current.ApiKeyHash == "" {
			return nil, Conflict("The device key was revoked; enroll the phone again")
		}
	}
	updated, err := stores.Update(ctx, cid, DeviceUpdate{
		Enabled:        input.Enabled,
		FcmToken:       input.FcmToken,
		Brand:          input.Brand,
		Manufacturer:   input.Manufacturer,
		Model:          input.Model,
		Serial:         input.Serial,
		BuildID:        input.BuildID,
		OS:             input.OS,
		OSVersion:      input.OSVersion,
		AppVersionName: input.AppVersionName,
		AppVersionCode: input.AppVersionCode,
		SimCardCount:   input.SimCardCount,
	})
	if err != nil {
		return nil, err
	}
	if updated == nil {
		return nil, NotFound("Device not found")
	}
	return updated, nil
}

// RevokeDeviceWithUpdate atomically applies any validated field updates from input
// while disabling the device and permanently clearing its API key hash (spec/auth.md#revocation).
func RevokeDeviceWithUpdate(
	ctx context.Context,
	stores DeviceStore,
	deviceID string,
	input UpdateDeviceInput,
) (*Device, error) {
	if err := validateUpdateDeviceInput(deviceID, input); err != nil {
		return nil, err
	}
	cid := CanonicalID(deviceID)
	f := false
	updated, err := stores.Update(ctx, cid, DeviceUpdate{
		Enabled:         &f,
		ClearApiKeyHash: true,
		FcmToken:        input.FcmToken,
		Brand:           input.Brand,
		Manufacturer:    input.Manufacturer,
		Model:           input.Model,
		Serial:          input.Serial,
		BuildID:         input.BuildID,
		OS:              input.OS,
		OSVersion:       input.OSVersion,
		AppVersionName:  input.AppVersionName,
		AppVersionCode:  input.AppVersionCode,
		SimCardCount:    input.SimCardCount,
	})
	if err != nil {
		return nil, err
	}
	if updated == nil {
		return nil, NotFound("Device not found")
	}
	return updated, nil
}

// RevokeDevice disables a device and permanently clears its API key hash (spec/auth.md#revocation).
func RevokeDevice(ctx context.Context, stores DeviceStore, deviceID string) (*Device, error) {
	return RevokeDeviceWithUpdate(ctx, stores, deviceID, UpdateDeviceInput{})
}

// GetDevice returns a device by ID or (nil, nil) if malformed or not found.
func GetDevice(ctx context.Context, stores DeviceStore, deviceID string) (*Device, error) {
	if !IsUUID(deviceID) {
		return nil, nil
	}
	return stores.GetByID(ctx, CanonicalID(deviceID))
}

// GetDevices lists all registered devices.
func GetDevices(ctx context.Context, stores DeviceStore) ([]Device, error) {
	return stores.List(ctx)
}

// RequireDevice returns a device by ID or 404 NotFound when missing.
func RequireDevice(ctx context.Context, stores DeviceStore, deviceID string) (*Device, error) {
	dev, err := GetDevice(ctx, stores, deviceID)
	if err != nil {
		return nil, err
	}
	if dev == nil {
		return nil, NotFound("Device not found")
	}
	return dev, nil
}
