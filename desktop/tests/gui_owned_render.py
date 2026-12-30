import ctypes
from ctypes import wintypes as W
from pathlib import Path
import sys
from unittest.mock import patch
sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
from PIL import Image
from huiji import gui
from huiji.photo_import import new_report
from huiji.photo_dialogs import PhotoReviewDialog
ctypes.windll.shcore.SetProcessDpiAwareness(1)
u=ctypes.WinDLL('user32',use_last_error=True);g=ctypes.WinDLL('gdi32',use_last_error=True)
u.GetDC.argtypes=[W.HWND];u.GetDC.restype=W.HDC;u.ReleaseDC.argtypes=[W.HWND,W.HDC]
u.PrintWindow.argtypes=[W.HWND,W.HDC,W.UINT]
g.CreateCompatibleDC.argtypes=[W.HDC];g.CreateCompatibleDC.restype=W.HDC;g.CreateCompatibleBitmap.argtypes=[W.HDC,ctypes.c_int,ctypes.c_int];g.CreateCompatibleBitmap.restype=W.HBITMAP;g.SelectObject.argtypes=[W.HDC,W.HGDIOBJ];g.SelectObject.restype=W.HGDIOBJ;g.DeleteObject.argtypes=[W.HGDIOBJ];g.DeleteDC.argtypes=[W.HDC]
class BIH(ctypes.Structure):_fields_=[('size',W.DWORD),('width',W.LONG),('height',W.LONG),('planes',W.WORD),('bits',W.WORD),('compression',W.DWORD),('imageSize',W.DWORD),('xp',W.LONG),('yp',W.LONG),('used',W.DWORD),('important',W.DWORD)]
g.GetDIBits.argtypes=[W.HDC,W.HBITMAP,W.UINT,W.UINT,ctypes.c_void_p,ctypes.c_void_p,W.UINT]
def owned(window,path):
 window.update_idletasks();window.update();h=window.winfo_id();w=window.winfo_width();height=window.winfo_height();dc=u.GetDC(h);mem=g.CreateCompatibleDC(dc);bmp=g.CreateCompatibleBitmap(dc,w,height);old=g.SelectObject(mem,bmp)
 try:
  assert u.PrintWindow(h,mem,3),'PrintWindow failed'
  info=BIH(ctypes.sizeof(BIH),w,-height,1,32,0,w*height*4,0,0,0,0);buf=ctypes.create_string_buffer(w*height*4)
  assert g.GetDIBits(mem,bmp,0,height,buf,ctypes.byref(info),0)
  im=Image.frombytes('RGB',(w,height),buf.raw,'raw','BGRX');im.save(path)
 finally:g.SelectObject(mem,old);g.DeleteObject(bmp);g.DeleteDC(mem);u.ReleaseDC(h,dc)
root=Path('build-tmp/v030/owned-preview');root.mkdir(exist_ok=True)
with patch.object(gui,'is_configured',return_value=False):
 app=gui.App();app.geometry('1250x850+20+20');app.auto_query.set(False);project,tid=new_report(root/'work','照片报告示例','无录音也可整理');app.set_project(project);app.update();owned(app,root/'main.png');app.destroy()
print('Saved app-owned window render')
