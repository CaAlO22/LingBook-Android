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
        const inputStream = resolver.openInputStream(uri);
        const reader = new BufferedReader(new InputStreamReader(inputStream, Charset.forName('UTF-8')));
        let sb = '';
        let line: string | null;
        // @ts-ignore - Java interop returns null when done
        while ((line = reader.readLine()) != null) {
          sb += line + '\n';
        }
        reader.close();
        inputStream.close();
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
