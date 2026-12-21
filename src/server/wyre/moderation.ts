import z from 'zod';
import { dbDeviceAccounts, dbDevices, dbSessions, dbUsers } from '../core/authDb';
import { verifyPassword } from '../core/auth';
import { ObjectId } from '../core/database';
import { env } from '../core/env';
import { AppError, ValidationError } from '../core/errors';
import { deleteStoredFile } from '../core/storage';
import type { UserInfo } from '../core/types';

import { endCall, endRemoteControlSession } from './calls';
import {
  dbAdminActions,
  dbCallInvites,
  dbCallSignals,
  dbCalls,
  dbChannelComments,
  dbChannelPosts,
  dbChannels,
  dbChats,
  dbDrafts,
  dbFamilyInvites,
  dbFamilyLinks,
  dbFcmTokens,
  dbMessageBookmarks,
  dbMessages,
  dbNotificationJobs,
  dbProfiles,
  dbPushActionTokens,
  dbPushSubscriptions,
  dbQuietCareAlerts,
  dbReminders,
  dbScheduledMessages,
  dbSettings,
  dbSharedNotes,
  dbStories,
  dbStoryViews,
  dbTopics,
  dbUserBlocks,
  dbWebAuthnCredentials,
  dbYandexLinkRequests,
} from './db';
import { activeWarnings, requireVerifiedProfile } from './profile';

type ProfileDoc = NonNullable<Awaited<ReturnType<typeof dbProfiles.findOne>>>;
type StaffRole = ProfileDoc['role'];

const roleRank: Record<StaffRole, number> = { user: 0, moderator: 1, admin: 2, owner: 3 };

/** Ten years in minutes — the ceiling for any ban or warning duration. */
const MAX_DURATION_MINUTES = 5_256_000;

const durationSchema = z.number().positive().max(MAX_DURATION_MINUTES).nullable();

export async function requireStaff(user: UserInfo | null, minimum: Exclude<StaffRole, 'user'> = 'moderator') {
  const actor = await requireVerifiedProfile(user);
  if (roleRank[actor.role] < roleRank[minimum]) {
    throw new AppError('Недостаточно прав для этого действия', 403, 'FORBIDDEN');
  }
  return actor;
}

async function targetProfile(targetId: string) {
  if (!ObjectId.isValid(targetId)) throw new ValidationError('Пользователь не найден');
  const target = await dbProfiles.findOne({ _id: new ObjectId(targetId) });
  if (!target) throw new ValidationError('Пользователь не найден');
  return target;
}

function assertCanTarget(actor: ProfileDoc, target: ProfileDoc) {
  if (target.role === 'owner' || roleRank[actor.role] <= roleRank[target.role]) {
    throw new AppError('Нельзя применить действие к пользователю с равными или более высокими правами', 403, 'FORBIDDEN');
  }
}

/** Moderators see only the domain and first letter of an email address. */
function maskEmail(email: string) {
  const [local, domain] = (email ?? '').split('@');
  if (!domain) return '***';
  return `${local.slice(0, 1) || '*'}***@${domain}`;
}

export async function logAction(actor: ProfileDoc, target: ProfileDoc, action: string, details: string) {
  await dbAdminActions.insertOne({
    actorId: actor._id.toString(),
    actorName: actor.name,
    targetId: target._id.toString(),
    targetName: target.name,
    action,
    details,
    createdAt: new Date(),
  });
}

export const moderationQueries = {
  adminUsers: async (args: unknown, { user }: { user: UserInfo | null }) => {
    const actor = await requireStaff(user);
    const { query } = z.object({ query: z.string().trim().max(100).default('') }).parse(args);
    const normalized = query.toLowerCase();
    const canSeeEmail = roleRank[actor.role] >= roleRank.admin;
    const profiles = await dbProfiles.fetch({ isDecoy: { $ne: true }, isService: { $ne: true } }, { sort: { createdAt: 1 }, limit: 200 });
    return profiles
      .filter((profile) => !normalized || `${profile.name} ${profile.username} ${profile.email}`.toLowerCase().includes(normalized))
      .map((profile) => {
        const warnings = activeWarnings(profile);
        return {
          id: profile._id.toString(),
          name: profile.name,
          username: `@${profile.username}`,
          email: canSeeEmail ? profile.email : maskEmail(profile.email),
          createdAt: new Date(profile.createdAt).toISOString(),
          lastSeenAt: profile.lastSeenAt ? new Date(profile.lastSeenAt).toISOString() : null,
          initials: profile.initials,
          colors: [profile.colors[0], profile.colors[1]],
          warnings: warnings.length,
          warningReasons: warnings.map((warning) => warning.reason),
          warningDetails: warnings.map((warning) => ({
            reason: warning.reason,
            issuedAt: warning.issuedAt,
            expiresAt: warning.expiresAt ?? null,
          })),
          role: profile.role,
          badge: profile.badge ?? undefined,
          banned: Boolean(profile.bannedUntil && new Date(profile.bannedUntil).getTime() > Date.now()),
          bannedUntil: profile.bannedUntil ?? null,
          banReason: profile.banReason ?? null,
        };
      });
  },

  adminLog: async (_args: unknown, { user }: { user: UserInfo | null }) => {
    await requireStaff(user);
    const entries = await dbAdminActions.fetch({}, { sort: { createdAt: -1 }, limit: 200 });
    return entries.map((entry) => ({
      id: entry._id.toString(),
      actor: entry.actorName,
      action: `${entry.action}: ${entry.targetName}${entry.details ? ` · ${entry.details}` : ''}`,
      time: new Date(entry.createdAt).toLocaleString('ru-RU'),
      raw: {
        actorId: entry.actorId,
        targetId: entry.targetId,
        action: entry.action,
        targetName: entry.targetName,
        details: entry.details,
        createdAt: new Date(entry.createdAt).toISOString(),
      },
    }));
  },

  /**
   * Device inspection for staff. Only coarse metadata is exposed: the opaque
   * device cookie and raw fingerprint material never leave the server.
   */
  adminUserDevices: async (args: unknown, { user }: { user: UserInfo | null }) => {
    await requireStaff(user);
    const { targetId } = z.object({ targetId: z.string() }).parse(args);
    const target = await targetProfile(targetId);
    const links = await dbDeviceAccounts.fetch({ userId: target.userId }, { sort: { lastSeenAt: -1 }, limit: 50 });
    const devices = links.length ? await dbDevices.fetch({ _id: { $in: links.map((link) => link.deviceId) } }) : [];
    const byId = new Map(devices.map((device) => [device._id.toString(), device]));
    return Promise.all(links.map(async (link) => {
      const device = byId.get(link.deviceId.toString());
      const accountCount = await dbDeviceAccounts.countDocuments({ deviceId: link.deviceId });
      return {
        deviceId: link.deviceId.toString(),
        platform: device?.platform ?? 'Устройство',
        browser: device?.userAgentFamily ?? 'Браузер',
        firstSeenAt: link.firstSeenAt,
        lastSeenAt: link.lastSeenAt,
        activeSessions: await dbSessions.countDocuments({ deviceId: link.deviceId, expiresAt: { $gt: new Date() } }),
        // A shared family computer is normal, so staff sees the count explicitly.
        accountCount,
        shared: accountCount > 1,
        banned: Boolean(device?.bannedUntil && new Date(device.bannedUntil).getTime() > Date.now()),
        banReason: device?.banReason ?? null,
      };
    }));
  },

  adminDeviceAccounts: async (args: unknown, { user }: { user: UserInfo | null }) => {
    await requireStaff(user, 'admin');
    const { deviceId } = z.object({ deviceId: z.string().refine(ObjectId.isValid) }).parse(args);
    const links = await dbDeviceAccounts.fetch({ deviceId: new ObjectId(deviceId) }, { sort: { lastSeenAt: -1 }, limit: 50 });
    const profiles = links.length ? await dbProfiles.fetch({ userId: { $in: links.map((link) => link.userId) } }) : [];
    const byUser = new Map(profiles.map((profile) => [profile.userId.toString(), profile]));
    return links.map((link) => {
      const profile = byUser.get(link.userId.toString());
      return {
        profileId: profile?._id.toString() ?? null,
        name: profile?.name ?? 'Пользователь',
        username: profile ? `@${profile.username}` : '',
        role: profile?.role ?? 'user',
        lastSeenAt: link.lastSeenAt,
        banned: Boolean(profile?.bannedUntil && new Date(profile.bannedUntil).getTime() > Date.now()),
      };
    });
  },
};

export const moderationMutations = {
  issueWarning: async (args: unknown, { user }: { user: UserInfo | null }) => {
    const actor = await requireStaff(user);
    const { targetId, reason, durationMinutes } = z
      .object({ targetId: z.string(), reason: z.string().trim().min(3).max(500), durationMinutes: durationSchema.default(null) })
      .parse(args);
    const target = await targetProfile(targetId);
    assertCanTarget(actor, target);
    const warnings = activeWarnings(target);
    if (warnings.length >= 2) throw new ValidationError('У пользователя уже два активных предупреждения');
    const warning = {
      reason,
      issuedAt: new Date(),
      issuedBy: actor._id.toString(),
      expiresAt: durationMinutes ? new Date(Date.now() + durationMinutes * 60_000) : null,
    };
    await dbProfiles.updateOne({ _id: target._id }, { $push: { warnings: warning }, $set: { updatedAt: new Date() } });
    await logAction(actor, target, 'Предупреждение', durationMinutes ? `${reason} · срок: ${formatDuration(durationMinutes)}` : reason);
    return { warnings: warnings.length + 1, expiresAt: warning.expiresAt };
  },

  removeWarning: async (args: unknown, { user }: { user: UserInfo | null }) => {
    const actor = await requireStaff(user);
    const { targetId, issuedAt } = z.object({ targetId: z.string(), issuedAt: z.string() }).parse(args);
    const target = await targetProfile(targetId);
    assertCanTarget(actor, target);
    const warning = (target.warnings ?? []).find((entry) => new Date(entry.issuedAt).toISOString() === issuedAt);
    if (!warning) throw new ValidationError('Предупреждение не найдено или уже снято');
    await dbProfiles.updateOne(
      { _id: target._id },
      { $pull: { warnings: { issuedAt: new Date(warning.issuedAt), issuedBy: warning.issuedBy } }, $set: { updatedAt: new Date() } },
    );
    await logAction(actor, target, 'Снято предупреждение', warning.reason);
    return { warnings: (target.warnings ?? []).length - 1 };
  },

  setUserBadge: async (args: unknown, { user }: { user: UserInfo | null }) => {
    const actor = await requireStaff(user, 'admin');
    const { targetId, badge } = z.object({ targetId: z.string(), badge: z.enum(['dev', 'official']).nullable() }).parse(args);
    const target = await targetProfile(targetId);
    assertCanTarget(actor, target);
    await dbProfiles.updateOne({ _id: target._id }, { $set: { badge, updatedAt: new Date() } });
    await logAction(actor, target, 'Изменён бейдж', badge ?? 'снят');
    return { badge };
  },

  setUserRole: async (args: unknown, { user }: { user: UserInfo | null }) => {
    const actor = await requireStaff(user, 'owner');
    const { targetId, role } = z.object({ targetId: z.string(), role: z.enum(['user', 'moderator', 'admin']) }).parse(args);
    const target = await targetProfile(targetId);
    if (target.role === 'owner') throw new AppError('Роль владельца задаётся только через OWNER_EMAIL', 403, 'FORBIDDEN');
    assertCanTarget(actor, target);
    await dbProfiles.updateOne({ _id: target._id }, { $set: { role, updatedAt: new Date() } });
    await logAction(actor, target, 'Изменена роль', role);
    return { role };
  },

  banUser: async (args: unknown, { user }: { user: UserInfo | null }) => {
    const actor = await requireStaff(user);
    const { targetId, reason, durationMinutes, cascadeDevices } = z
      .object({ targetId: z.string(), reason: z.string().trim().min(3).max(500), durationMinutes: durationSchema.default(null), cascadeDevices: z.boolean().default(false) })
      .parse(args);
    if (durationMinutes === null && roleRank[actor.role] < roleRank.admin) {
      throw new AppError('Постоянная блокировка доступна только администратору', 403, 'FORBIDDEN');
    }
    if (cascadeDevices && roleRank[actor.role] < roleRank.admin) {
      throw new AppError('Каскадная блокировка устройств доступна только администратору', 403, 'FORBIDDEN');
    }
    const target = await targetProfile(targetId);
    assertCanTarget(actor, target);
    const bannedUntil = durationMinutes === null ? new Date('9999-12-31T23:59:59.999Z') : new Date(Date.now() + durationMinutes * 60_000);
    await dbProfiles.updateOne({ _id: target._id }, { $set: { bannedUntil, banReason: reason, updatedAt: new Date() } });
    await dbSessions.deleteMany({ userId: target.userId });
    await dbPushSubscriptions.deleteMany({ userId: target.userId.toString() });
    let bannedDevices = 0;
    if (cascadeDevices) {
      // Cascade covers every device the account has actually used, and each
      // device ban also revokes that device's other sessions.
      const links = await dbDeviceAccounts.fetch({ userId: target.userId }, { limit: 100 });
      for (const link of links) {
        await dbDevices.updateOne({ _id: link.deviceId }, { $set: { bannedUntil, banReason: reason, bannedBy: actor._id.toString() } });
        await dbSessions.deleteMany({ deviceId: link.deviceId });
        bannedDevices += 1;
      }
    }
    const logDetails = durationMinutes === null
      ? (cascadeDevices ? `${reason} · устройств: ${bannedDevices}` : reason)
      : (cascadeDevices ? `${reason} · срок: ${formatDuration(durationMinutes)} · устройств: ${bannedDevices}` : `${reason} · срок: ${formatDuration(durationMinutes)}`);
    await logAction(actor, target, durationMinutes === null ? 'Постоянная блокировка' : 'Временная блокировка', logDetails);
    return { bannedUntil, bannedDevices };
  },

  banDevice: async (args: unknown, { user }: { user: UserInfo | null }) => {
    const actor = await requireStaff(user, 'admin');
    const { deviceId, targetId, reason, durationMinutes } = z.object({
      deviceId: z.string().refine(ObjectId.isValid),
      targetId: z.string(),
      reason: z.string().trim().min(3).max(500),
      durationMinutes: durationSchema.default(null),
    }).parse(args);
    const target = await targetProfile(targetId);
    assertCanTarget(actor, target);
    const device = await dbDevices.findOne({ _id: new ObjectId(deviceId) });
    if (!device) throw new ValidationError('Устройство не найдено');
    const link = await dbDeviceAccounts.findOne({ deviceId: device._id, userId: target.userId });
    if (!link) throw new ValidationError('Это устройство не связано с пользователем');
    const bannedUntil = durationMinutes === null ? new Date('9999-12-31T23:59:59.999Z') : new Date(Date.now() + durationMinutes * 60_000);
    await dbDevices.updateOne({ _id: device._id }, { $set: { bannedUntil, banReason: reason, bannedBy: actor._id.toString() } });
    await dbSessions.deleteMany({ deviceId: device._id });
    await logAction(actor, target, 'Блокировка устройства', durationMinutes === null ? reason : `${reason} · срок: ${formatDuration(durationMinutes)}`);
    return { banned: true, bannedUntil };
  },

  unbanDevice: async (args: unknown, { user }: { user: UserInfo | null }) => {
    const actor = await requireStaff(user, 'admin');
    const { deviceId, targetId } = z.object({ deviceId: z.string().refine(ObjectId.isValid), targetId: z.string() }).parse(args);
    const target = await targetProfile(targetId);
    assertCanTarget(actor, target);
    const device = await dbDevices.findOne({ _id: new ObjectId(deviceId) });
    if (!device) throw new ValidationError('Устройство не найдено');
    const link = await dbDeviceAccounts.findOne({ deviceId: device._id, userId: target.userId });
    if (!link) throw new ValidationError('Это устройство не связано с пользователем');
    await dbDevices.updateOne({ _id: device._id }, { $set: { bannedUntil: null, banReason: null, bannedBy: null } });
    await logAction(actor, target, 'Разблокировка устройства', '');
    return { banned: false };
  },

  unbanUser: async (args: unknown, { user }: { user: UserInfo | null }) => {
    const actor = await requireStaff(user, 'admin');
    const { targetId } = z.object({ targetId: z.string() }).parse(args);
    const target = await targetProfile(targetId);
    assertCanTarget(actor, target);
    await dbProfiles.updateOne({ _id: target._id }, { $set: { bannedUntil: null, banReason: null, updatedAt: new Date() } });
    await logAction(actor, target, 'Блокировка снята', '');
    return { banned: false };
  },

  /**
   * Full account deletion by staff. Direct chats die with their history,
   * group messages stay attributed to the deleted author, and the action is
   * logged before the profile disappears.
   */
  deleteUserAccount: async (args: unknown, { user }: { user: UserInfo | null }) => {
    const actor = await requireStaff(user, 'admin');
    const { targetId, reason } = z
      .object({ targetId: z.string(), reason: z.string().trim().min(3).max(500) })
      .parse(args);
    const target = await targetProfile(targetId);
    assertCanTarget(actor, target);
    if (target.isService) throw new ValidationError('Сервисные аккаунты удалить нельзя');

    await logAction(actor, target, 'Удаление аккаунта', reason);
    await deleteAccountCascade(target.userId);
    return { deleted: true };
  },

  /**
   * Self-service account deletion. Requires the exact username and, when the
   * login password is enabled, that password with the same attempt limits as
   * password sign-in. Owners and decoy sessions cannot delete the account.
   */
  deleteOwnAccount: async (args: unknown, { user }: { user: UserInfo | null }) => {
    const profile = await requireVerifiedProfile(user);
    if (profile.isDecoy || profile.isService) throw new ValidationError('Действие недоступно');
    if (profile.role === 'owner' || (env.OWNER_EMAIL && profile.email === env.OWNER_EMAIL)) {
      throw new AppError('Владелец не может удалить аккаунт', 403, 'FORBIDDEN');
    }
    const { confirm, password } = z
      .object({ confirm: z.string().max(100), password: z.string().max(128).optional() })
      .parse(args);
    const candidate = confirm.trim().replace(/^@+/, '').toLowerCase();
    if (candidate !== profile.usernameLower) throw new ValidationError('Введите свой username для подтверждения');

    const account = await dbUsers.findOne({ _id: profile.userId });
    if (account?.loginPasswordVerifier) {
      if (!password) throw new ValidationError('Введите пароль', 'INVALID_PASSWORD');
      if (account.loginPasswordLockedUntil && account.loginPasswordLockedUntil.getTime() > Date.now()) {
        throw new ValidationError('Слишком много попыток. Попробуйте позже.', 'PASSWORD_RATE_LIMIT');
      }
      if (!await verifyPassword(password, account.loginPasswordVerifier)) {
        const attempts = (account.loginPasswordFailedAttempts ?? 0) + 1;
        await dbUsers.updateOne(
          { _id: account._id },
          { $set: { loginPasswordFailedAttempts: attempts, loginPasswordLockedUntil: attempts >= 5 ? new Date(Date.now() + 15 * 60_000) : null } },
        );
        throw new ValidationError('Неверный пароль', attempts >= 5 ? 'PASSWORD_LOCKED' : 'INVALID_PASSWORD');
      }
      await dbUsers.updateOne({ _id: account._id }, { $set: { loginPasswordFailedAttempts: 0, loginPasswordLockedUntil: null } });
    }

    await logAction(profile, profile, 'Удаление аккаунта', 'самостоятельно');
    await deleteAccountCascade(profile.userId);
    return { deleted: true };
  },
};

type ChatDoc = NonNullable<Awaited<ReturnType<typeof dbChats.findOne>>>;

/** Removes a group that has no members left together with everything inside it. */
async function deleteGroupCascade(chat: ChatDoc) {
  const chatId = chat._id.toString();
  const [messages, calls] = await Promise.all([
    dbMessages.fetch({ chatId }),
    dbCalls.fetch({ chatId }),
  ]);
  for (const message of messages) {
    if (message.filePath) await deleteStoredFile(message.filePath).catch(() => undefined);
    for (const voice of Object.values(message.voiceTranslations ?? {})) {
      if (voice?.filePath) await deleteStoredFile(voice.filePath).catch(() => undefined);
    }
  }
  const callIds = calls.map((call) => call._id.toString());
  await Promise.all([
    messages.length ? dbMessageBookmarks.deleteMany({ messageId: { $in: messages.map((message) => message._id.toString()) } }) : Promise.resolve(),
    dbDrafts.deleteMany({ chatId }),
    dbScheduledMessages.deleteMany({ chatId }),
    dbReminders.deleteMany({ chatId }),
    dbSharedNotes.deleteMany({ chatId }),
    dbTopics.deleteMany({ chatId }),
    callIds.length ? dbCallSignals.deleteMany({ callId: { $in: callIds } }) : Promise.resolve(),
    dbCallInvites.deleteMany({ chatId }),
    callIds.length ? dbCallInvites.deleteMany({ callId: { $in: callIds } }) : Promise.resolve(),
    dbCalls.deleteMany({ chatId }),
    dbMessages.deleteMany({ chatId }),
  ]);
  await dbChats.deleteOne({ _id: chat._id });
}

/**
 * Shared account-deletion cascade used by staff deletion and self-deletion.
 * Applies to the primary account and its linked decoy profile:
 * - active calls: the account leaves, Remote Control ends, <2 left ends the call;
 * - groups: ownership is handed over (admin first, otherwise the first member),
 *   messages authored by the account stay in the group history;
 * - direct chats are removed completely, including message files in storage;
 * - personal rows, channels, sessions (including decoy sessions), push/FCM/
 *   push-action tokens, device links, orphaned non-banned devices and avatars.
 */
export async function deleteAccountCascade(userId: ObjectId, _options: { reason?: string } = {}) {
  const userIdString = userId.toString();
  const settings = await dbSettings.findOne({ userId: userIdString });
  const targetIds: ObjectId[] = [userId];
  const targetIdStrings: string[] = [userIdString];
  if (settings?.decoyUserId && ObjectId.isValid(settings.decoyUserId) && settings.decoyUserId !== userIdString) {
    const decoyId = new ObjectId(settings.decoyUserId);
    const decoyProfile = await dbProfiles.findOne({ userId: decoyId, isDecoy: true });
    if (decoyProfile) {
      targetIds.push(decoyId);
      targetIdStrings.push(settings.decoyUserId);
    }
  }
  const profiles: ProfileDoc[] = [];
  for (const id of targetIds) {
    const profile = await dbProfiles.findOne({ userId: id });
    if (profile) profiles.push(profile);
  }
  const deviceIds = new Map<string, ObjectId>();

  for (let index = 0; index < targetIds.length; index += 1) {
    const uid = targetIds[index];
    const uidString = targetIdStrings[index];

    // Active calls: leave, end Remote Control, finish the call if nobody is left.
    const calls = await dbCalls.fetch({ status: { $in: ['ringing', 'active'] }, memberIds: uidString }, { limit: 200 });
    for (const call of calls) {
      const now = new Date();
      const participants = (call.participants ?? []).map((participant) =>
        participant.userId === uidString ? { ...participant, state: 'left' as const, leftAt: now, lastPingAt: null } : participant,
      );
      await dbCalls.updateOne({ _id: call._id }, { $set: { participants } });
      await endRemoteControlSession(call._id, [uidString]);
      const remaining = participants.filter((participant) => participant.state === 'joined' || participant.state === 'invited');
      if (remaining.length < 2) {
        await endCall(call._id, 'hangup');
        await dbCallSignals.deleteMany({ callId: call._id.toString() });
      }
    }

    // Chats: direct chats die completely, groups keep their history.
    const chats = await dbChats.fetch({ memberIds: uidString }, { limit: 500 });
    for (const chat of chats) {
      const chatId = chat._id.toString();
      if (chat.kind === 'direct') {
        const messages = await dbMessages.fetch({ chatId }, { limit: 2000 });
        for (const message of messages) {
          if (message.filePath) await deleteStoredFile(message.filePath).catch(() => undefined);
          for (const voice of Object.values(message.voiceTranslations ?? {})) {
            if (voice?.filePath) await deleteStoredFile(voice.filePath).catch(() => undefined);
          }
        }
        await Promise.all([
          dbMessages.deleteMany({ chatId }),
          dbTopics.deleteMany({ chatId }),
          dbSharedNotes.deleteMany({ chatId }),
          dbCalls.deleteMany({ chatId }),
          dbCallSignals.deleteMany({ chatId }),
          dbCallInvites.deleteMany({ chatId }),
        ]);
        await dbChats.deleteOne({ _id: chat._id });
        continue;
      }
      const removed = (chat.members ?? []).find((member) => member.userId === uidString);
      const members = (chat.members ?? []).filter((member) => member.userId !== uidString);
      const memberIds = (chat.memberIds ?? []).filter((id) => id !== uidString);
      if (memberIds.length === 0) {
        await deleteGroupCascade(chat);
        continue;
      }
      let createdBy = chat.createdBy;
      let nextMembers = members;
      if (createdBy === uidString || removed?.role === 'owner') {
        const successor = members.find((member) => member.role === 'admin') ?? members[0];
        if (successor) {
          createdBy = successor.userId;
          nextMembers = members.map((member) => (member.userId === successor.userId ? { ...member, role: 'owner' as const } : member));
        }
      }
      await dbChats.updateOne({ _id: chat._id }, { $set: { createdBy, memberIds, members: nextMembers } });
    }

    // Personal rows and content authored by the account.
    await dbMessageBookmarks.deleteMany({ userId: uidString });
    await dbDrafts.deleteMany({ userId: uidString });
    await dbScheduledMessages.deleteMany({ userId: uidString });
    await dbReminders.deleteMany({ userId: uidString });
    await dbWebAuthnCredentials.deleteMany({ userId: uidString });
    await dbStoryViews.deleteMany({ viewerId: uidString });
    const ownStories = await dbStories.fetch({ authorId: uidString }, { limit: 500 });
    for (const story of ownStories) {
      if (story.filePath) await deleteStoredFile(story.filePath).catch(() => undefined);
      await dbStoryViews.deleteMany({ storyId: story._id.toString() });
      await dbStories.deleteOne({ _id: story._id });
    }
    await dbUserBlocks.deleteMany({ $or: [{ blockerId: uidString }, { blockedId: uidString }] });
    await dbFamilyInvites.deleteMany({ guardianId: uidString });
    await dbFamilyLinks.deleteMany({ $or: [{ guardianId: uidString }, { childId: uidString }] });
    await dbQuietCareAlerts.deleteMany({ $or: [{ subjectId: uidString }, { recipientId: uidString }] });
    await dbNotificationJobs.deleteMany({ recipientId: uidString });
    await dbYandexLinkRequests.deleteMany({ userId: uid });

    // Channels: subscriptions are pulled, owned channels die with their posts.
    await dbChannels.updateMany({ subscriberIds: uidString }, { $pull: { subscriberIds: uidString } });
    const ownedChannels = await dbChannels.fetch({ ownerId: uidString }, { limit: 50 });
    for (const channel of ownedChannels) {
      const channelId = channel._id.toString();
      await dbChannelPosts.deleteMany({ channelId });
      await dbChannelComments.deleteMany({ channelId });
      await dbChannels.deleteOne({ _id: channel._id });
    }
    await dbChannelPosts.deleteMany({ authorId: uidString });
    await dbChannelComments.deleteMany({ authorId: uidString });

    const links = await dbDeviceAccounts.fetch({ userId: uid }, { limit: 100 });
    for (const link of links) deviceIds.set(link.deviceId.toString(), link.deviceId);
  }

  // Auth identity, push and device links for both the primary and decoy slots.
  await dbSessions.deleteMany({ userId: { $in: targetIds } });
  await dbPushSubscriptions.deleteMany({ userId: { $in: targetIdStrings } });
  await dbFcmTokens.deleteMany({ userId: { $in: targetIdStrings } });
  await dbPushActionTokens.deleteMany({ userId: { $in: targetIdStrings } });
  await dbDeviceAccounts.deleteMany({ userId: { $in: targetIds } });
  // Only devices with no remaining accounts are removed, and a device under an
  // active ban keeps its record so the ban survives account deletion.
  for (const deviceId of deviceIds.values()) {
    if (await dbDeviceAccounts.countDocuments({ deviceId }) > 0) continue;
    const device = await dbDevices.findOne({ _id: deviceId });
    if (!device) continue;
    const activelyBanned = Boolean(device.bannedUntil && new Date(device.bannedUntil).getTime() > Date.now());
    if (activelyBanned) continue;
    await dbDevices.deleteOne({ _id: deviceId });
  }
  for (const profile of profiles) {
    if (profile.avatarPath) await deleteStoredFile(profile.avatarPath).catch(() => undefined);
    await dbProfiles.deleteOne({ _id: profile._id });
  }
  await dbUsers.deleteMany({ _id: { $in: targetIds } });
  await dbSettings.deleteMany({ userId: { $in: targetIdStrings } });
}

export function formatDuration(durationMinutes: number) {
  const days = Math.floor(durationMinutes / 1440);
  const hours = Math.floor((durationMinutes % 1440) / 60);
  const minutes = Math.round(durationMinutes % 60);
  const parts: string[] = [];
  if (days) parts.push(`${days} д`);
  if (hours) parts.push(`${hours} ч`);
  if (minutes || !parts.length) parts.push(`${minutes} мин`);
  return parts.join(' ');
}

/**
 * Timed warnings are additionally swept by the scheduler so the stored list
 * matches what every lazy reader already computes.
 */
export async function processExpiredWarnings() {
  const now = new Date();
  await dbProfiles.updateMany(
    { warnings: { $elemMatch: { expiresAt: { $ne: null, $lte: now } } } },
    { $pull: { warnings: { expiresAt: { $ne: null, $lte: now } } } },
  );
}
