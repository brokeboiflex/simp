/**
 * Mirrors the DTOs under `android/app/src/main/java/com/vernu/sms/dtos/`.
 * Field names match what the backend expects (snake_case stays snake_case
 * because that's what the OpenAPI spec dictates).
 */

export interface RegisterDeviceInput {
  enabled?: boolean;
  fcmToken?: string;
  simCardCount?: number;
  brand?: string;
  manufacturer?: string;
  model?: string;
  buildId?: string;
  os?: string;
  appVersionCode?: number;
  appVersionName?: string;
}

export interface ApiResponse<T> {
  success: boolean;
  data: T;
  message?: string;
}
