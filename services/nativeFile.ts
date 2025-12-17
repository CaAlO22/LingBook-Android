// Minimal HBuilderX (HTML5+) Android file picker adapter
// Returns file text content selected via system file picker
export async function pickFileTextViaPlus(): Promise<string> {
  const anyWindow = window as any;
  const plusObj = anyWindow.plus;
  if (!plusObj) throw new Error('plus runtime not available');

  const Intent = plusObj.android.importClass('android.content.Intent');
  const BufferedReader = plusObj.android.importClass('java.io.BufferedReader');
  const InputStreamReader = plusObj.android.importClass('java.io.InputStreamReader');
  const Charset = plusObj.android.importClass('java.nio.charset.Charset');

  const activity = plusObj.android.runtimeMainActivity();
  const REQUEST_CODE = 10086;

  return new Promise<string>((resolve, reject) => {
    const handler = function (requestCode: number, resultCode: number, data: any) {
      try {
        if (requestCode !== REQUEST_CODE || !data) {
          return;
        }
        const uri = data.getData();
        const resolver = activity.getContentResolver();
        const inputStream = plusObj.android.invoke(resolver, 'openInputStream', uri);
        if (!inputStream) throw new Error('无法打开输入流');
        const reader = new BufferedReader(new InputStreamReader(inputStream, Charset.forName('UTF-8')));
        let sb = '';
        let line: string | null;
        // @ts-ignore - Java interop returns null when done
        while ((line = reader.readLine()) != null) {
          sb += line + '\n';
        }
        reader.close();
        plusObj.android.invoke(inputStream, 'close');
        resolve(sb);
      } catch (e: any) {
        reject(new Error(e?.message || String(e)));
      } finally {
        // @ts-ignore
        activity.onActivityResult = null;
      }
    };

    // @ts-ignore - assign Android callback
    activity.onActivityResult = handler;

    // Prefer system document picker to avoid camera-only chooser
    const intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
    intent.addCategory(Intent.CATEGORY_OPENABLE);
    intent.setType('*/*');
    intent.putExtra(Intent.EXTRA_MIME_TYPES, [
      'application/json',
      'text/plain',
      'application/octet-stream'
    ]);
    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
    // Use chooser with explicit title
    const chooser = Intent.createChooser(intent, '选择笔记文件');
    activity.startActivityForResult(chooser, REQUEST_CODE);
  });
}

export async function saveFileTextViaPlus(fileName: string, text: string, mime: string = 'application/octet-stream'): Promise<void> {
  const anyWindow = window as any;
  const plusObj = anyWindow.plus;
  if (!plusObj) throw new Error('plus runtime not available');
  const Intent = plusObj.android.importClass('android.content.Intent');
  const JString = plusObj.android.importClass('java.lang.String');
  const BufferedOutputStream = plusObj.android.importClass('java.io.BufferedOutputStream');
  const JArray = plusObj.android.importClass('java.lang.reflect.Array');
  const activity = plusObj.android.runtimeMainActivity();
  const REQUEST_CODE = 10087;
  return new Promise<void>((resolve, reject) => {
    const handler = function (requestCode: number, resultCode: number, data: any) {
      try {
        if (requestCode !== REQUEST_CODE || !data) return;
        const uri = data.getData();
        const resolver = activity.getContentResolver();
        const output = plusObj.android.invoke(resolver, 'openOutputStream', uri, 'w');
        if (!output) throw new Error('无法打开输出流');
        const bos = new BufferedOutputStream(output);
        const jstr = new JString(text ?? '');
        const bytes = plusObj.android.invoke(jstr, 'getBytes', 'UTF-8');
        const len = bytes ? plusObj.android.invoke(JArray, 'getLength', bytes) ?? text.length : 0;
        if (bytes && len > 0) {
          plusObj.android.invoke(bos, 'write', bytes, 0, len);
        }
        bos.flush();
        bos.close();
        plusObj.android.invoke(output, 'close');
        resolve();
      } catch (e: any) {
        reject(new Error(e?.message || String(e)));
      } finally {
        // @ts-ignore
        activity.onActivityResult = null;
      }
    };
    // @ts-ignore
    activity.onActivityResult = handler;
    const intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
    intent.addCategory(Intent.CATEGORY_OPENABLE);
    intent.setType(mime);
    intent.putExtra(Intent.EXTRA_TITLE, fileName);
    intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION | 0x00000040 /* FLAG_GRANT_PERSISTABLE_URI_PERMISSION */);
    const chooser = Intent.createChooser(intent, '保存笔记文件');
    activity.startActivityForResult(chooser, REQUEST_CODE);
  });
}

export async function saveFileBase64ViaPlus(fileName: string, base64: string, mime: string = 'application/pdf'): Promise<void> {
  const anyWindow = window as any;
  const plusObj = anyWindow.plus;
  if (!plusObj) throw new Error('plus runtime not available');
  const Intent = plusObj.android.importClass('android.content.Intent');
  const Base64 = plusObj.android.importClass('android.util.Base64');
  const BufferedOutputStream = plusObj.android.importClass('java.io.BufferedOutputStream');
  const JArray = plusObj.android.importClass('java.lang.reflect.Array');
  const activity = plusObj.android.runtimeMainActivity();
  const REQUEST_CODE = 10088;
  return new Promise<void>((resolve, reject) => {
    const handler = function (requestCode: number, resultCode: number, data: any) {
      try {
        if (requestCode !== REQUEST_CODE || !data) return;
        const uri = data.getData();
        const resolver = activity.getContentResolver();
        const output = plusObj.android.invoke(resolver, 'openOutputStream', uri, 'w');
        if (!output) throw new Error('无法打开输出流');
        const bos = new BufferedOutputStream(output);
        const safe = String(base64 ?? '').trim();
        const commaIdx = safe.indexOf(',');
        const pure = commaIdx >= 0 ? safe.slice(commaIdx + 1) : safe;
        const bytes = Base64.decode(pure, Base64.DEFAULT);
        const len = bytes ? plusObj.android.invoke(JArray, 'getLength', bytes) ?? 0 : 0;
        if (!bytes || len <= 0) throw new Error('无效的PDF数据');
        plusObj.android.invoke(bos, 'write', bytes, 0, len);
        bos.flush();
        bos.close();
        plusObj.android.invoke(output, 'close');
        resolve();
      } catch (e: any) {
        reject(new Error(e?.message || String(e)));
      } finally {
        // @ts-ignore
        activity.onActivityResult = null;
      }
    };
    // @ts-ignore
    activity.onActivityResult = handler;
    const intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
    intent.addCategory(Intent.CATEGORY_OPENABLE);
    intent.setType(mime);
    intent.putExtra(Intent.EXTRA_TITLE, fileName);
    intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION | 0x00000040 /* FLAG_GRANT_PERSISTABLE_URI_PERMISSION */);
    const chooser = Intent.createChooser(intent, '保存PDF文件');
    activity.startActivityForResult(chooser, REQUEST_CODE);
  });
}
