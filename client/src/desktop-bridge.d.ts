interface SujiStudyDesktopBridge {
  pickVideoFile?: () => Promise<string | string[] | null | undefined> | string | string[] | null | undefined;
  pickMaterialFiles?: (kind: string) => Promise<string | string[] | null | undefined> | string | string[] | null | undefined;
}

interface Window {
  sujistudyDesktop?: SujiStudyDesktopBridge;
}
