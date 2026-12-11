/** Branded OTP email for the Wyre sign-in / sign-up flow. */
function escapeHtml(value: string) {
  return value.replace(/[&<>"']/g, (character) => ({
    '&': '&amp;',
    '<': '&lt;',
    '>': '&gt;',
    '"': '&quot;',
    "'": '&#039;',
  })[character] ?? character);
}

export function magicLinkEmail({
  email,
  code,
  magicLinkUrl,
}: {
  name: string;
  email: string;
  magicLinkUrl: string;
  code: string;
}) {
  const spaced = escapeHtml(code.replace(/\s+/g, ''));
  const safeEmail = escapeHtml(email);
  const safeMagicLink = escapeHtml(magicLinkUrl);
  return `<!doctype html>
<html lang="ru">
  <head>
    <meta charset="utf-8" />
    <meta name="viewport" content="width=device-width, initial-scale=1.0" />
    <meta name="color-scheme" content="light dark" />
    <meta name="supported-color-schemes" content="light dark" />
    <meta name="format-detection" content="telephone=no, date=no, address=no, email=no" />
    <title>Код входа в Wyre</title>
    <style>
      :root {
        color-scheme: light dark;
        supported-color-schemes: light dark;
      }
      a[x-apple-data-detectors], .otp-code a {
        color: inherit !important;
        text-decoration: none !important;
        font-size: inherit !important;
        font-family: inherit !important;
        font-weight: inherit !important;
        line-height: inherit !important;
      }
      @media (prefers-color-scheme: dark) {
        .email-body {
          background-color: #0D091A !important;
          color: #FFFFFF !important;
        }
        .email-card {
          background-color: #1A1233 !important;
          border-color: #3B2D66 !important;
        }
        .email-title,
        .email-strong {
          color: #FFFFFF !important;
        }
        .email-muted {
          color: #E2DAF7 !important;
        }
        .email-foot {
          color: #C9BFE6 !important;
        }
        .otp-cell {
          background-color: #2A1D52 !important;
          border-color: #6D4EC9 !important;
        }
        .otp-code {
          color: #FFFFFF !important;
        }
        .email-btn {
          background-color: #5B3DF5 !important;
          color: #FFFFFF !important;
        }
        .email-link {
          color: #D8CCFF !important;
        }
      }
    </style>
  </head>
  <body class="email-body" bgcolor="#F3EEFF" style="margin:0;padding:32px 16px;background-color:#F3EEFF;font-family:'Segoe UI',Helvetica,Arial,sans-serif;color:#1A1033;">
    <table role="presentation" width="100%" cellpadding="0" cellspacing="0" border="0" class="email-body" bgcolor="#F3EEFF" style="background-color:#F3EEFF;">
      <tr>
        <td align="center">
          <table role="presentation" width="100%" cellpadding="0" cellspacing="0" border="0" class="email-card" bgcolor="#FFFFFF" style="max-width:460px;margin:0 auto;background-color:#FFFFFF;border-radius:20px;border:1px solid #DDD3FA;">
            <tr>
              <td style="padding:32px 28px;">
                <table role="presentation" cellpadding="0" cellspacing="0" border="0">
                  <tr>
                    <td align="center" valign="middle" width="44" height="44" bgcolor="#3B1D8E" style="width:44px;height:44px;border-radius:12px;background-color:#3B1D8E;color:#FFFFFF;font-family:'Segoe UI',Helvetica,Arial,sans-serif;font-weight:700;font-size:20px;line-height:44px;text-align:center;">
                      W
                    </td>
                  </tr>
                </table>

                <h1 class="email-title" style="margin:22px 0 10px;font-family:'Segoe UI',Helvetica,Arial,sans-serif;font-size:22px;font-weight:700;line-height:28px;letter-spacing:-0.02em;color:#1A1033;">
                  Код входа в Wyre
                </h1>

                <p class="email-muted" style="margin:0 0 22px;font-family:'Segoe UI',Helvetica,Arial,sans-serif;font-size:14px;line-height:22px;color:#2E2252;">
                  Введите этот код на экране подтверждения для
                  <strong class="email-strong" style="color:#1A1033;font-weight:700;">${safeEmail}</strong>.
                  Код действует ограниченное время и используется один раз.
                </p>

                <table role="presentation" width="100%" cellpadding="0" cellspacing="0" border="0" style="margin:0 0 24px;">
                  <tr>
                    <td align="center" class="otp-cell" bgcolor="#F3EEFF" style="background-color:#F3EEFF;border:2px solid #C9B8F8;border-radius:14px;padding:18px 12px;text-align:center;">
                      <span class="otp-code" style="color:#1A1033;font-family:'SFMono-Regular',Consolas,'Liberation Mono',Menlo,monospace;font-size:32px;font-weight:700;letter-spacing:8px;line-height:38px;text-decoration:none;display:inline-block;">${spaced}</span>
                    </td>
                  </tr>
                </table>

                <table role="presentation" width="100%" cellpadding="0" cellspacing="0" border="0" style="margin:0 0 20px;">
                  <tr>
                    <td align="center">
                      <a href="${safeMagicLink}" class="email-btn" style="display:inline-block;padding:13px 24px;border-radius:12px;background-color:#3B1D8E;color:#FFFFFF;font-family:'Segoe UI',Helvetica,Arial,sans-serif;font-size:14px;font-weight:700;line-height:20px;text-decoration:none;">
                        Войти в Wyre
                      </a>
                    </td>
                  </tr>
                </table>

                <p class="email-muted" style="margin:0;font-family:'Segoe UI',Helvetica,Arial,sans-serif;font-size:13px;line-height:20px;color:#2E2252;">
                  Или откройте ссылку на этом устройстве:<br />
                  <a href="${safeMagicLink}" class="email-link" style="color:#3B1D8E;font-weight:600;word-break:break-all;text-decoration:underline;">${safeMagicLink}</a>
                </p>

                <p class="email-foot" style="margin:22px 0 0;font-family:'Segoe UI',Helvetica,Arial,sans-serif;font-size:12px;line-height:18px;color:#43356E;">
                  Если вы не запрашивали вход в Wyre — просто проигнорируйте это письмо.
                </p>
              </td>
            </tr>
          </table>
        </td>
      </tr>
    </table>
  </body>
</html>`;
}
