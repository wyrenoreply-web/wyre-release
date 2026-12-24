// Firebase Cloud Messaging sender for the Android shell (background push).
//
// Implemented directly against the FCM HTTP v1 API with a service-account
// JWT: no Firebase Admin SDK dependency. All three FIREBASE_* variables must
// be filled in .env (values come from the service-account JSON); when they are
// empty, FCM is simply off and Web Push keeps its role.
//
// Messages are always data-only (no `notification` block) and high priority so
// the native service receives them without a running WebView, including when
// the app is swiped away, the screen is off or the phone just rebooted.
import { createSign } from 'node:crypto';

import { env } from '../core/env';

import { dbFcmTokens } from './db';

/** Ringing/cancel pushes are only useful while the call is still ringing. */
export const CALL_PUSH_TTL_SECONDS = 30;
/** A message notification stays valid for an hour while the device is offline. */
export const MESSAGE_PUSH_TTL_SECONDS = 3600;

export interface FcmSendOptions {
  priority?: 'normal' | 'high';
  ttlSeconds?: number;
}

export interface FcmSendResult {
  configured: boolean;
  /** Registered devices the message was addressed to. */
  total: number;
  /** Devices that accepted the message. */
  sent: number;
  /** Dead registrations removed after 404/410/UNREGISTERED. */
  removed: number;
  /** Transient failures (network, 5xx, quota). */
  failed: number;
}

const EMPTY_RESULT: FcmSendResult = { configured: false, total: 0, sent: 0, removed: 0, failed: 0 };

export function fcmConfigured() {
  return Boolean(env.FIREBASE_PROJECT_ID && env.FIREBASE_CLIENT_EMAIL && env.FIREBASE_PRIVATE_KEY);
}

function base64url(input: Buffer | string) {
  return Buffer.from(input).toString('base64url');
}

let cachedAccessToken: { token: string; expiresAt: number } | null = null;

async function fcmAccessToken(): Promise<string> {
  if (cachedAccessToken && Date.now() < cachedAccessToken.expiresAt - 60_000) return cachedAccessToken.token;
  const now = Math.floor(Date.now() / 1000);
  const header = base64url(JSON.stringify({ alg: 'RS256', typ: 'JWT' }));
  const payload = base64url(JSON.stringify({
    iss: env.FIREBASE_CLIENT_EMAIL,
    scope: 'https://www.googleapis.com/auth/firebase.messaging',
    aud: env.FCM_OAUTH_URL,
    iat: now,
    exp: now + 3600,
  }));
  const signer = createSign('RSA-SHA256');
  signer.update(`${header}.${payload}`);
  const signature = base64url(signer.sign(env.FIREBASE_PRIVATE_KEY.replace(/\\n/g, '\n')));
  const response = await fetch(env.FCM_OAUTH_URL, {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: new URLSearchParams({ grant_type: 'urn:ietf:params:oauth:grant-type:jwt-bearer', assertion: `${header}.${payload}.${signature}` }),
    signal: AbortSignal.timeout(15_000),
  });
  if (!response.ok) throw new Error(`FCM auth failed: ${response.status}`);
  const data = await response.json() as { access_token?: string; expires_in?: number };
  if (!data.access_token) throw new Error('FCM auth returned no token');
  cachedAccessToken = { token: data.access_token, expiresAt: Date.now() + (data.expires_in ?? 3600) * 1000 };
  return cachedAccessToken.token;
}

/** True when FCM rejected the registration token itself (uninstall, token rotation). */
function isDeadToken(status: number, body: string) {
  if (status === 404 || status === 410) return true;
  return /UNREGISTERED|NOT_FOUND|INVALID_ARGUMENT/.test(body) && /registration|token|unregistered|not registered/i.test(body);
}

/**
 * Sends a data-only high-priority message to every registered Android install
 * of the user. Data-only (no `notification` block) so the app always builds the
 * notification itself with the correct channel, ringtone and action buttons.
 * Dead tokens are removed from the database immediately.
 */
export async function sendFcmToUser(
  userId: string,
  data: Record<string, string>,
  options: FcmSendOptions = {},
): Promise<FcmSendResult> {
  if (!fcmConfigured()) return { ...EMPTY_RESULT };
  const registrations = await dbFcmTokens.fetch({ userId }, { limit: 50 });
  if (!registrations.length) return { ...EMPTY_RESULT, configured: true };
  const result: FcmSendResult = { configured: true, total: registrations.length, sent: 0, removed: 0, failed: 0 };
  let accessToken: string;
  try {
    accessToken = await fcmAccessToken();
  } catch (error) {
    console.error('FCM: не удалось получить токен доступа:', error instanceof Error ? error.message : 'unknown');
    result.failed = registrations.length;
    return result;
  }
  const priority = options.priority ?? 'high';
  const ttlSeconds = Math.max(0, Math.round(options.ttlSeconds ?? MESSAGE_PUSH_TTL_SECONDS));
  const endpoint = `${env.FCM_API_BASE_URL.replace(/\/$/, '')}/v1/projects/${env.FIREBASE_PROJECT_ID}/messages:send`;
  await Promise.all(registrations.map(async (registration) => {
    try {
      const response = await fetch(endpoint, {
        method: 'POST',
        headers: { Authorization: `Bearer ${accessToken}`, 'Content-Type': 'application/json' },
        body: JSON.stringify({
          message: {
            token: registration.token,
            data,
            android: {
              priority,
              ttl: `${ttlSeconds}s`,
              // Data-only messages must not be collapsed by FCM: each call or
              // message event carries its own eventId/callId.
            },
          },
        }),
        signal: AbortSignal.timeout(15_000),
      });
      if (response.ok) {
        result.sent += 1;
        return;
      }
      const body = await response.text().catch(() => '');
      if (isDeadToken(response.status, body)) {
        await dbFcmTokens.deleteOne({ _id: registration._id });
        result.removed += 1;
      } else {
        result.failed += 1;
        console.error(`FCM: отправка не удалась (${response.status})`);
      }
    } catch {
      // Transient network errors are fine; the next event will retry.
      result.failed += 1;
    }
  }));
  return result;
}

/** Cancels a ringing notification on every device of the user (answer/decline/hangup/timeout). */
export async function sendCallCancelToUser(userId: string, callId: string, reason: string) {
  return sendFcmToUser(userId, { type: 'call_cancel', callId, reason }, { priority: 'high', ttlSeconds: CALL_PUSH_TTL_SECONDS });
}
