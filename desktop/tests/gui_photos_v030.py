from pathlib import Path
import sys,json,socket,uuid
from contextlib import ExitStack
from unittest.mock import patch
sys.path[:0]=[str(Path(__file__).resolve().parents[1]),str(Path(__file__).resolve().parent)]
from PIL import Image,ImageDraw
from huiji import gui
from huiji.photo_dialogs import NewReportDialog,PhotoReviewDialog
from huiji.archive import Project
from gui_smoke import drain,assert_visible
from owned_capture import screenshot
from gui_smoke_v020 import FakePlayer,forbidden
out=Path(__file__).resolve().parents[1]/'build-tmp'/('photos-v030-'+uuid.uuid4().hex[:8]);out.mkdir()
try:
 import ctypes
 ctypes.windll.shcore.SetProcessDpiAwareness(1)
except Exception:pass
messages=[];errors=[];app=None
try:
 with ExitStack() as stack:
  for target in ['socket.create_connection','huiji.credentials._api','huiji.gui.load_credentials','huiji.controller.load_credentials','huiji.xfyun.submit','huiji.xfyun.query','huiji.gui.webbrowser.open']:
   stack.enter_context(patch(target,forbidden))
  stack.enter_context(patch.object(socket.socket,'connect',forbidden));stack.enter_context(patch.object(gui,'AudioPlayer',FakePlayer))
  stack.enter_context(patch.object(gui,'is_configured',return_value=False))
  for kind in ['showinfo','showerror','askyesno']:
   stack.enter_context(patch.object(gui.messagebox,kind,lambda title,text,k=kind,**kw: messages.append((k,title,str(text))) or k=='askyesno'))
  app=gui.App();app.geometry('1250x850+30+25');app.workspace=out/'workspace';app.auto_query.set(False);app.report_callback_exception=lambda *args:errors.append(str(args));drain(app)
  app.new_report_dialog();dialog=next(x for x in app.winfo_children() if isinstance(x,NewReportDialog));dialog.title_var.set('没有录音的现场照片');dialog.speaker.set('合成测试');dialog.create();drain(app,worker=True)
  assert app.project and app.talk_id and not app.records('recordings')
  sources=[]
  for n,date in [(1,'2026:10:17 12:01:00'),(2,'2026:10:17 12:00:00'),(3,None)]:
   im=Image.new('RGB',(1200,850),'#282f35');draw=ImageDraw.Draw(im);draw.rectangle((140,90,1060,710),fill='white',outline='blue',width=10);draw.text((230,160),'Synthetic PPT '+str(n),fill='black');ex=Image.Exif()
   if date:ex[34665]={36867:date}
   path=out/f'photo{n}.jpg';im.save(path,exif=ex);im.close();sources.append(path)
  with patch.object(gui.ImageGrab,'grabclipboard',return_value=[str(x) for x in sources]):app.paste_photos()
  drain(app,worker=True);review=next(x for x in app.winfo_children() if isinstance(x,PhotoReviewDialog));drain(app)
  assert review.ordered()[0]['filename']=='photo2.jpg';assert '时区未记录' in review.tree.item(review.tree.get_children()[0],'values')[1]
  assert_visible(review,review.add_button,'review confirm action');screenshot(review,out/'review.png');review.geometry('780x540');drain(app);assert_visible(review,review.add_button,'small review confirm action');review.commit();drain(app,worker=True)
  assert len(app.records('slides'))==3
  assert all(x['recordingId'] is None for x in app.records('slides'))
  assert '拍摄时间' in app.photo_note.get()
  app.scene_prior_enabled.set(False);app.batch_crop();drain(app,worker=True)
  assert any(x.get('pptCrop') for x in app.records('slides'))
  screenshot(app,out/'photos.png');assert app.photo_tree.winfo_height()>=85,'photo list needs header and rows'
  for geometry in ['1150x790+30+25','1250x850+30+25']:
   app.geometry(geometry);drain(app);assert app.photo_tree.winfo_height()>=75,('photo list needs usable rows',geometry);assert_visible(app,app.photo_note_label,'photo evidence note '+geometry);assert app.original_canvas.winfo_height()>80,('photo preview too small',geometry,app.original_canvas.winfo_height())
  with patch.object(gui.ImageGrab,'grabclipboard',return_value=Image.new('RGB',(80,50),'#dcdada')):app.paste_photos()
  drain(app,worker=True);review=next(x for x in app.winfo_children() if isinstance(x,PhotoReviewDialog));assert '未记录' in review.tree.item(review.tree.get_children()[0],'values')[1];review.commit();drain(app,worker=True)
  assert len(app.records('slides'))==4;assert not list(app.workspace.glob('.clipboard-*'))
  with patch.object(gui.ImageGrab,'grabclipboard',return_value=[str(sources[0])]):app.paste_photos()
  drain(app,worker=True);next(x for x in app.winfo_children() if isinstance(x,PhotoReviewDialog)).commit();drain(app,worker=True);assert len(app.records('slides'))==4
  first=app.talk_id;app.create_report_record(title='第二份记录',project=app.project);drain(app,worker=True);assert app.talk_id!=first and not app.records('slides')
  app.talks.selection_clear(0,'end');app.talks.selection_set(0);app.select_talk();drain(app);assert app.talk_id==first and len(app.records('slides'))==4
  export=app.project.export_report(first,out/'photos-only.zip');again=Project.import_zip(export,out/'roundtrip');assert len(again.manifest['slides'])==4 and not again.manifest['recordings']
  assert not errors,errors;assert not [m for m in messages if m[0]=='showerror'],messages
  report={'success':True,'checks':['new report dialog','clipboard file list preview','EXIF local display and ordering','PNG bitmap paste','duplicate skipped','batch cropping without audio','new report in same meeting and switch back','ZIP reimport with originals','1150/1250px layouts','no network/credentials'],'messages':messages,'screenshots':['review.png','photos.png'],'output':str(out)}
except Exception:
 import traceback
 report={'success':False,'failure':traceback.format_exc(),'messages':messages,'errors':errors,'output':str(out)}
finally:
 if app:
  try:app.destroy()
  except Exception:pass
(out/'validation.json').write_text(json.dumps(report,ensure_ascii=False,indent=2),'utf-8');print(json.dumps(report,ensure_ascii=False));raise SystemExit(0 if report['success'] else 1)
