'use strict';

const { contextBridge, ipcRenderer } = require('electron');

contextBridge.exposeInMainWorld('sujistudyDesktop', Object.freeze({
  pickVideoFile: () => ipcRenderer.invoke('sujistudy:pick-video-file'),
  pickMaterialFiles: (kind) => ipcRenderer.invoke('sujistudy:pick-material-files', kind),
}));
