import { createServer as createHttpServer } from 'node:http';
import { createServer as createHttpsServer } from 'node:https';
import { existsSync } from 'node:fs';
import { networkInterfaces } from 'node:os';
import path from 'node:path';
import express, { type NextFunction, type Request, type Response } from 'express';
import { Server as SocketServer } from 'socket.io';
import z from 'zod';

import {
  authMiddleware,
  destroySession,
  loginWithCode,
  loginWithMagicToken,
  loginWithPassword,
  loginWithQrToken,
  resolveUserFromCookie,
  sendLoginCode,
  type UserRequest,
} from './core/auth';
import { closeDatabase, connectDatabase, databaseEvents } from './core/database';
import { deviceMiddleware, type DeviceRequest } from './core/devices';
import { env } from './core/env';
import { AppError, normalizeError } from './core/errors';
import { resolveHttpsConfiguration } from './core/https';
import { isLiveData } from './core/liveData';
import type { RpcContext } from './core/types';
import { registerStorageRoutes } from './core/storage';
import { wyreMutations, wyreQueries } from './wyre';
import { processStaleCalls, setCallControlEmitter } from './wyre/calls';
import { registerPushActionRoutes } from './wyre/pushAction';
import { registerYandexAuthRoutes } from './wyre/yandexAuth';
import { processDueReminders, processExpiredMessages, processScheduledMessages, setPresenceEmitter } from './wyre/chats';
import { buildExport, processAutoDnd } from './wyre/settings';
import { processNotificationJobs, reconcileMissedNotifications } from './wyre/notifications';
import { processQuietCare } from './wyre/family';
import { processExpiredWarnings } from './wyre/moderation';
import { ensureServiceAccounts } from './wyre/service';

type RpcHandler = (args: unknown, context: RpcContext) => Promise<unknown> | unknown;
const queries = Object.fromEntries(
  Object.entries(wyreQueries).map(([name, handler]) => [`wyre.${name}`, handler as RpcHandler]),
);
const mutations = Object.fromEntries(
  Object.entries(wyreMutations).map(([name, handler]) => [`wyre.${name}`, handler as RpcHandler]),
);

function assertSameOrigin(req: Request) {
  const origin = req.headers.origin;
  if (!origin) return;
  const allowed = new URL(env.SITE_URL).origin;
  if (origin !== allowed && env.NODE_ENV === 'production') {
    throw new AppError('Запрос с постороннего сайта отклонён', 403, 'CSRF');
  }
}

async function execute(handler: RpcHandler, args: unknown, req: UserRequest) {
  const result = await handler(args ?? {}, {
    user: req.user ?? null,
    sessionTokenHash: req.sessionTokenHash,
  });
  return isLiveData(result) ? result.fetch() : result;
}

async function start() {
  await connectDatabase();
  await ensureServiceAccounts();

  const app = express();
  if (env.TRUST_PROXY) app.set('trust proxy', 1);
  app.disable('x-powered-by');
  app.use((_req, res, next) => {
    res.setHeader('X-Content-Type-Options', 'nosniff');
    res.setHeader('Referrer-Policy', 'strict-origin-when-cross-origin');
    res.setHeader('Permissions-Policy', 'camera=(self), microphone=(self), display-capture=(self)');
    res.setHeader('Content-Security-Policy', "frame-ancestors 'self'");
    if (env.NODE_ENV === 'production') res.setHeader('Strict-Transport-Security', 'max-age=31536000; includeSubDomains');
    next();
  });
  app.use(express.json({ limit: '1mb' }));
  app.use(deviceMiddleware);
  app.use(authMiddleware);

  app.get('/api/health', (_req, res) => res.json({ ok: true }));
  app.post('/api/auth/send-code', async (req, res, next) => {
    try {
      assertSameOrigin(req);
      res.json(await sendLoginCode(req.body?.email, req.ip ?? 'unknown'));
    } catch (error) {
      next(error);
    }
  });
  app.post('/api/auth/verify-code', async (req, res, next) => {
    try {
      assertSameOrigin(req);
      res.json(await loginWithCode(req.body?.email, req.body?.code, res, { userAgent: req.get('user-agent'), ip: req.ip, device: (req as DeviceRequest).device }));
    } catch (error) {
      next(error);
    }
  });
  app.post('/api/auth/magic-link', async (req, res, next) => {
    try {
      assertSameOrigin(req);
      res.json(await loginWithMagicToken(req.body?.token, res, { userAgent: req.get('user-agent'), ip: req.ip, device: (req as DeviceRequest).device }));
    } catch (error) {
      next(error);
    }
  });
  app.post('/api/auth/password', async (req, res, next) => {
    try {
      assertSameOrigin(req);
      res.json(await loginWithPassword(req.body?.email, req.body?.password, res, { userAgent: req.get('user-agent'), ip: req.ip, device: (req as DeviceRequest).device }));
    } catch (error) {
      next(error);
    }
  });
  // JSON variant only: the design client owns the /auth/qr route and must receive
  // the SPA shell for GET /auth/qr?token=..., so there is no server-side GET handler.
  app.post('/api/auth/qr', async (req: UserRequest, res, next) => {
    try {
      assertSameOrigin(req);
      await loginWithQrToken(req.body?.token, res, { userAgent: req.get('user-agent'), ip: req.ip, device: (req as DeviceRequest).device });
      res.json({ ok: true });
    } catch (error) {
      next(error);
    }
  });
  app.post('/api/auth/logout', async (req: UserRequest, res, next) => {
    try {
      assertSameOrigin(req);
      await destroySession(req, res);
      res.json({ ok: true });
    } catch (error) {
      next(error);
    }
  });
  app.get('/api/export/:format', async (req: UserRequest, res, next) => {
    try {
      const format = z.enum(['json', 'txt', 'pdf']).parse(req.params.format);
      const file = await buildExport(req.user ?? null, format);
      res.setHeader('Content-Type', file.contentType);
      res.setHeader('Content-Disposition', `attachment; filename="wyre-export.${file.extension}"`);
      res.send(file.body);
    } catch (error) { next(error); }
  });

  app.post('/api/rpc/query', async (req: UserRequest, res, next) => {
    try {
      const method = String(req.body?.method ?? '');
      const handler = queries[method];
      if (!handler) throw new AppError('Метод не найден', 404, 'METHOD_NOT_FOUND');
      res.json({ data: await execute(handler, req.body?.args, req) });
    } catch (error) {
      next(error);
    }
  });
  app.post('/api/rpc/mutation', async (req: UserRequest, res, next) => {
    try {
      assertSameOrigin(req);
      const method = String(req.body?.method ?? '');
      const handler = mutations[method];
      if (!handler) throw new AppError('Метод не найден', 404, 'METHOD_NOT_FOUND');
      res.json({ data: await execute(handler, req.body?.args, req) });
    } catch (error) {
      next(error);
    }
  });
  app.post('/api/rpc/call', async (req: UserRequest, res, next) => {
    try {
      assertSameOrigin(req);
      const method = String(req.body?.method ?? '');
      const handler = mutations[method] ?? queries[method];
      if (!handler) throw new AppError('Метод не найден', 404, 'METHOD_NOT_FOUND');
      res.json({ data: await execute(handler, req.body?.args, req) });
    } catch (error) {
      next(error);
    }
  });

  registerStorageRoutes(app);
  registerPushActionRoutes(app);
  registerYandexAuthRoutes(app);

  // The built web client is plain static files (design/dist by default:
  // index.html + sw.js). There is no Vite middleware: the same server serves
  // the API, sockets and the single-page app in every mode.
  const clientDir = path.resolve(process.cwd(), env.CLIENT_DIST);
  const indexFile = path.join(clientDir, 'index.html');
  const NO_CACHE = 'no-cache';
  app.use(express.static(clientDir, {
    index: false,
    setHeaders: (res, filePath) => {
      const name = path.basename(filePath);
      if (name === 'index.html' || name === 'sw.js') {
        res.setHeader('Cache-Control', NO_CACHE);
        return;
      }
      // Content-hashed bundles (Vite /assets/* or hash-in-name) never change in place.
      const relative = path.relative(clientDir, filePath).split(path.sep).join('/');
      if (/^assets\//.test(relative) || /\.[0-9a-f]{8,}\./i.test(name)) {
        res.setHeader('Cache-Control', 'public, max-age=31536000, immutable');
        return;
      }
      res.setHeader('Cache-Control', NO_CACHE);
    },
  }));

  // Unknown backend paths stay JSON 404s instead of falling into the SPA shell.
  const isBackendPath = (pathname: string) =>
    /^\/(api|uploads|socket\.io)(\/|$)/.test(pathname) || /^\/auth\/yandex(\/|$)/.test(pathname);
  app.use((req, res, next) => {
    if (!isBackendPath(req.path)) {
      next();
      return;
    }
    res.status(404).json({ error: { message: 'Не найдено', code: 'NOT_FOUND' } });
  });

  // Read-only update feed for the desktop and Android shells: no auth, no
  // directory listing, only installer/manifest file types. Registered before
  // the SPA fallback so /updates never resolves to index.html.
  const updatesDir = path.resolve(process.cwd(), env.UPDATES_DIR);
  const UPDATE_FILE = /\.(exe|yml|apk|json|blockmap)$/i;
  app.use('/updates', (req, res, next) => {
    if (req.method !== 'GET' && req.method !== 'HEAD') {
      res.status(405).json({ error: { message: 'Метод не поддерживается', code: 'METHOD_NOT_ALLOWED' } });
      return;
    }
    let requested: string;
    try {
      requested = decodeURIComponent(req.path);
    } catch {
      res.status(404).json({ error: { message: 'Не найдено', code: 'NOT_FOUND' } });
      return;
    }
    if (requested.includes('\0') || requested.split(/[\\/]/).some((segment) => segment === '..') || !UPDATE_FILE.test(requested)) {
      res.status(404).json({ error: { message: 'Не найдено', code: 'NOT_FOUND' } });
      return;
    }
    next();
  }, express.static(updatesDir, {
    index: false,
    dotfiles: 'deny',
    redirect: false,
    setHeaders: (res, filePath) => {
      const name = path.basename(filePath).toLowerCase();
      // Manifests must always be fresh; installers and APKs may be cached briefly.
      res.setHeader('Cache-Control', name === 'latest.yml' || name === 'latest.json' ? 'no-store' : 'no-cache');
    },
  }), (_req, res) => {
    res.status(404).json({ error: { message: 'Не найдено', code: 'NOT_FOUND' } });
  });

  // SPA fallback for GET navigations, including /auth/qr?token= and /auth/magic-link.
  app.get('*path', (_req, res, next) => {
    if (!existsSync(indexFile)) {
      res.status(503).type('text/plain').send('Клиент Wyre не собран: нет index.html в CLIENT_DIST');
      return;
    }
    res.setHeader('Cache-Control', NO_CACHE);
    // The client directory itself may live under a dot-prefixed path (e.g. a
    // test fixture); the file path is fixed by the server, not by the request.
    res.sendFile(indexFile, { dotfiles: 'allow' }, (error) => {
      if (error) next(error);
    });
  });

  app.use((error: unknown, _req: Request, res: Response, _next: NextFunction) => {
    const normalized = normalizeError(error);
    if (normalized.status >= 500) console.error(error);
    res.status(normalized.status).json({
      error: { message: normalized.message, code: normalized.code },
    });
  });

  const https = resolveHttpsConfiguration();
  const tlsEnabled = Boolean(https.options);
  const server = https.options
    ? createHttpsServer(https.options, app)
    : createHttpServer(app);
  const io = new SocketServer(server, { path: '/socket.io', serveClient: false });

  /**
   * A dead database must not turn into an endless stream of stack traces.
   * Connection failures are reported once, then the schedulers stay quiet until
   * MongoDB answers again.
   */
  let databaseDown = false;
  function isConnectionFailure(error: unknown) {
    const name = typeof error === 'object' && error && 'name' in error ? String(error.name) : '';
    return /MongoNetworkError|MongoServerSelectionError|MongoNotConnectedError|MongoTopologyClosedError/.test(name);
  }
  function reportSchedulerError(label: string, error: unknown) {
    if (isConnectionFailure(error)) {
      if (databaseDown) return;
      databaseDown = true;
      const message = error instanceof Error ? error.message : String(error);
      console.error(`MongoDB недоступна, фоновые задачи приостановлены: ${message}`);
      console.error('Проверьте, что процесс базы жив и что в каталоге данных нет устаревшего mongod.lock.');
      return;
    }
    console.error(`${label}:`, error);
  }
  function runScheduled(label: string, task: () => Promise<unknown>) {
    void task()
      .then(() => {
        if (databaseDown) {
          databaseDown = false;
          console.info('MongoDB снова доступна, фоновые задачи возобновлены.');
        }
      })
      .catch((error) => reportSchedulerError(label, error));
  }

  const scheduler = setInterval(() => {
    runScheduled('Ошибка планировщика сообщений', processScheduledMessages);
    if (databaseDown) return;
    runScheduled('Ошибка планировщика напоминаний', processDueReminders);
    runScheduled('Ошибка авто-DND', processAutoDnd);
    runScheduled('Ошибка доставки push', processNotificationJobs);
    runScheduled('Ошибка восстановления очереди push', reconcileMissedNotifications);
    runScheduled('Ошибка тихой заботы', processQuietCare);
    runScheduled('Ошибка очистки истёкших сообщений', processExpiredMessages);
    runScheduled('Ошибка очистки истёкших предупреждений', processExpiredWarnings);
    runScheduled('Ошибка очистки зависших звонков', processStaleCalls);
  }, 5_000);
  scheduler.unref();
  io.use(async (socket, next) => {
    try {
      const { user } = await resolveUserFromCookie(socket.request.headers.cookie);
      socket.data.user = user;
      // Per-user room: targeted pushes (call control events) reach every
      // signed-in device of one account without broadcasting to everyone.
      if (user) socket.join(`user:${user.id}`);
      next();
    } catch (error) {
      next(error instanceof Error ? error : new Error('Socket auth failed'));
    }
  });

  const notifyRealtime = (collection: string) => io.emit('wyre:changed', { collection });
  databaseEvents.on('change', notifyRealtime);
  setCallControlEmitter((event, targetUserId) => io.to(`user:${targetUserId}`).emit('wyre:call-control', event));
  setPresenceEmitter((userId, payload) => io.to(`user:${userId}`).emit('wyre:presence', payload));

  server.listen(env.PORT, '0.0.0.0', () => {
    const protocol = tlsEnabled ? 'https' : 'http';
    console.info(`Wyre запущен локально: ${protocol}://localhost:${env.PORT}`);
    const lanAddresses = Object.values(networkInterfaces())
      .flatMap((entries) => entries ?? [])
      .filter((entry) => entry.family === 'IPv4' && !entry.internal)
      .map((entry) => entry.address);
    for (const address of [...new Set(lanAddresses)]) {
      console.info(`Wyre в локальной сети: ${protocol}://${address}:${env.PORT}`);
    }
    if (https.source === 'proxy') console.info('TLS завершается на доверенном reverse proxy.');
    console.info(`Публичный адрес для OAuth/email: ${env.SITE_URL}`);
  });

  const shutdown = async () => {
    clearInterval(scheduler);
    databaseEvents.off('change', notifyRealtime);
    io.close();
    server.close();
    await closeDatabase();
  };
  process.once('SIGINT', () => void shutdown().finally(() => process.exit(0)));
  process.once('SIGTERM', () => void shutdown().finally(() => process.exit(0)));
}

start().catch((error) => {
  console.error('Не удалось запустить Wyre:', error);
  process.exitCode = 1;
});
