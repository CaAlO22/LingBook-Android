export const LING82_PREFIX = 'LING82GZ:';

const alphabet = '0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz-_~!$*()[]{}<>=+@%^.:';
const base = BigInt(alphabet.length);

function countLeadingZeros(bytes: Uint8Array): number {
  let i = 0;
  while (i < bytes.length && bytes[i] === 0) i++;
  return i;
}

function base82Encode(bytes: Uint8Array): string {
  if (bytes.length === 0) return '';
  const zeros = countLeadingZeros(bytes);
  let val = BigInt(0);
  for (let i = zeros; i < bytes.length; i++) {
    val = (val << BigInt(8)) + BigInt(bytes[i]);
  }
  let out = '';
  while (val > 0) {
    const rem = val % base;
    out = alphabet[Number(rem)] + out;
    val = val / base;
  }
  return alphabet[0].repeat(zeros) + out;
}

function base82Decode(text: string): Uint8Array {
  if (!text) return new Uint8Array();
  let i = 0;
  while (i < text.length && text[i] === alphabet[0]) i++;
  let val = BigInt(0);
  for (let j = i; j < text.length; j++) {
    const idx = alphabet.indexOf(text[j]);
    if (idx < 0) throw new Error('invalid base82 char');
    val = val * base + BigInt(idx);
  }
  const bytes: number[] = [];
  while (val > 0) {
    const b = Number(val % BigInt(256));
    bytes.push(b);
    val = val / BigInt(256);
  }
  bytes.reverse();
  const leading = new Uint8Array(i);
  const body = new Uint8Array(bytes);
  const out = new Uint8Array(leading.length + body.length);
  out.set(leading, 0);
  out.set(body, leading.length);
  return out;
}

async function gzipCompressText(text: string): Promise<Uint8Array> {
  const cs = new CompressionStream('gzip');
  const stream = new Blob([text]).stream().pipeThrough(cs);
  const buf = await new Response(stream).arrayBuffer();
  return new Uint8Array(buf);
}

async function gzipDecompressToText(bytes: Uint8Array): Promise<string> {
  const ds = new DecompressionStream('gzip');
  const stream = new Blob([bytes]).stream().pipeThrough(ds);
  return await new Response(stream).text();
}

export async function encodeLing82(obj: any): Promise<string> {
  const rawText = typeof obj === 'string' ? obj : JSON.stringify(obj);
  let compact = rawText;
  try {
    compact = JSON.stringify(JSON.parse(rawText));
  } catch {
    // if not valid JSON string, fall back to original text
  }
  const gz = await gzipCompressText(compact);
  const encoded = base82Encode(gz);
  return LING82_PREFIX + encoded;
}

export async function decodeLing82(text: string): Promise<any> {
  if (!text.startsWith(LING82_PREFIX)) {
    return JSON.parse(text);
  }
  const payload = text.slice(LING82_PREFIX.length);
  const gzBytes = base82Decode(payload);
  const jsonText = await gzipDecompressToText(gzBytes);
  return JSON.parse(jsonText);
}
