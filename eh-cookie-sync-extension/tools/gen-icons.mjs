/**
 * tools/gen-icons.mjs — generate icons/icon{16,48,128}.png with zero deps.
 *
 * Writes minimal valid PNGs by hand (signature + IHDR + IDAT + IEND) using
 * node:zlib for deflate and a small CRC32 table for chunk checksums.
 * Design: rounded blue square with an amber "cookie" and dark chips.
 *
 * Run: node tools/gen-icons.mjs   (or: npm run icons)
 */

import { deflateSync } from 'node:zlib';
import { mkdirSync, writeFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const outDir = join(here, '..', 'icons');

// --- CRC32 (IEEE 802.3, as used by PNG) ------------------------------------
const CRC_TABLE = (() => {
  const t = new Int32Array(256);
  for (let n = 0; n < 256; n++) {
    let c = n;
    for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
    t[n] = c;
  }
  return t;
})();

function crc32(buf) {
  let c = 0xffffffff;
  for (let i = 0; i < buf.length; i++) c = CRC_TABLE[(c ^ buf[i]) & 0xff] ^ (c >>> 8);
  return (c ^ 0xffffffff) >>> 0;
}

function chunk(type, data) {
  const len = Buffer.alloc(4);
  len.writeUInt32BE(data.length, 0);
  const typeBuf = Buffer.from(type, 'ascii');
  const crcBuf = Buffer.alloc(4);
  crcBuf.writeUInt32BE(crc32(Buffer.concat([typeBuf, data])), 0);
  return Buffer.concat([len, typeBuf, data, crcBuf]);
}

/** Encode an RGBA pixel buffer (width*height*4 bytes) as a PNG. */
function encodePng(width, height, rgba) {
  const sig = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]);
  const ihdr = Buffer.alloc(13);
  ihdr.writeUInt32BE(width, 0);
  ihdr.writeUInt32BE(height, 4);
  ihdr[8] = 8; // bit depth
  ihdr[9] = 6; // color type: RGBA
  // IHDR[10..12]: compression/filter/interlace = 0 (defaults)
  const stride = 1 + width * 4;
  const raw = Buffer.alloc(height * stride);
  for (let y = 0; y < height; y++) {
    raw[y * stride] = 0; // filter: none
    rgba.copy(raw, y * stride + 1, y * width * 4, (y + 1) * width * 4);
  }
  const idat = deflateSync(raw, { level: 9 });
  return Buffer.concat([
    sig,
    chunk('IHDR', ihdr),
    chunk('IDAT', idat),
    chunk('IEND', Buffer.alloc(0)),
  ]);
}

// --- drawing -----------------------------------------------------------------

const BG = [37, 99, 235]; // #2563eb blue
const COOKIE = [217, 119, 6]; // #d97706 amber
const CHIP = [120, 53, 15]; // #78350f dark brown

/** Chip offsets as fractions of size: [dx, dy, r] relative to center. */
const CHIPS = [
  [-0.11, -0.1, 0.055],
  [0.11, -0.04, 0.05],
  [-0.02, 0.12, 0.05],
  [0.13, 0.11, 0.038],
];

function draw(size) {
  const rgba = Buffer.alloc(size * size * 4);
  const cx = (size - 1) / 2;
  const cy = cx;
  const half = size / 2;
  const radius = size * 0.22; // rounded-square corner radius
  const cookieR = size * 0.3;
  const inRoundedSquare = (x, y) => {
    const qx = Math.abs(x - cx) - (half - radius);
    const qy = Math.abs(y - cy) - (half - radius);
    const dx = Math.max(qx, 0);
    const dy = Math.max(qy, 0);
    return dx * dx + dy * dy <= radius * radius;
  };
  const inCircle = (x, y, ccx, ccy, r) => {
    const dx = x - ccx;
    const dy = y - ccy;
    return dx * dx + dy * dy <= r * r;
  };

  for (let y = 0; y < size; y++) {
    for (let x = 0; x < size; x++) {
      const i = (y * size + x) * 4;
      let rgb = null;
      if (inRoundedSquare(x, y)) {
        rgb = BG;
        if (inCircle(x, y, cx, cy, cookieR)) {
          rgb = COOKIE;
          for (const [fx, fy, fr] of CHIPS) {
            if (inCircle(x, y, cx + fx * size, cy + fy * size, fr * size)) {
              rgb = CHIP;
              break;
            }
          }
        }
      }
      if (rgb) {
        rgba[i] = rgb[0];
        rgba[i + 1] = rgb[1];
        rgba[i + 2] = rgb[2];
        rgba[i + 3] = 255;
      } // else alpha 0 (transparent corners)
    }
  }
  return rgba;
}

mkdirSync(outDir, { recursive: true });
for (const size of [16, 48, 128]) {
  const png = encodePng(size, size, draw(size));
  const path = join(outDir, `icon${size}.png`);
  writeFileSync(path, png);
  console.log(`wrote ${path} (${png.length} bytes)`);
}