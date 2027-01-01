const { scrypt, timingSafeEqual } = require('node:crypto');

module.exports = async function handler(req, res) {
  res.setHeader('Cache-Control', 'no-store');
  if (req.method !== 'POST') {
    res.setHeader('Allow', 'POST');
    return res.status(405).json({ ok: false, error: 'Método no permitido.' });
  }

  const password = typeof req.body?.password === 'string' ? req.body.password : '';
  const stored = process.env.VEPIX_ADMIN_PASSWORD_HASH || '';
  const [salt, expected] = stored.split(':');

  if (!password || !salt || !expected) {
    return res.status(503).json({ ok: false, error: 'Acceso no configurado.' });
  }

  try {
    const actual = await new Promise((resolve, reject) => {
      scrypt(password, Buffer.from(salt, 'base64url'), 32, { N: 16384, r: 8, p: 1 }, (err, key) => {
        if (err) reject(err);
        else resolve(key);
      });
    });
    const expectedBuffer = Buffer.from(expected, 'base64url');
    const valid = expectedBuffer.length === actual.length && timingSafeEqual(expectedBuffer, actual);
    if (!valid) return res.status(401).json({ ok: false, error: 'Contraseña incorrecta.' });

    return res.status(200).json({ ok: true });
  } catch {
    return res.status(500).json({ ok: false, error: 'No se pudo validar el acceso.' });
  }
};
