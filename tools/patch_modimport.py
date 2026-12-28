import sys
src, dst = sys.argv[1], sys.argv[2]
s = open(src, encoding='utf-8').read()

def rep(old, new, count=1):
    global s
    n = s.count(old)
    if n != count:
        sys.exit('expected %d of %r, found %d' % (count, old[:70], n))
    s = s.replace(old, new)

rep('      const adv = ch === " " ? 7 : g[3];', '      const adv = ch === " " ? 7 : g[3] + (opts.gap || 0);')

a = s.index('<div id="mod-import-overlay"'); b = s.index('<div id="import-overlay"')
SP = '../pv3d/ui/spr/'
s = s[:a] + f'''<div id="mod-import-overlay" class="ft-overlay" role="dialog" aria-modal="true" aria-label="Mod Import">
      <div class="fq-win">
        <div class="fq-code"></div>
        <div class="fq-band"></div>
        <img class="fq-tic" src="{SP}FRM_TIT_C_ICON.webp" alt="">
        <div class="fq-title" id="mod-imp-title"></div>
        <div class="fq-sub" id="mod-imp-sub"></div>
        <button type="button" class="fq-row sel" id="mod-imp-select-btn">
          <img class="fq-arw" src="{SP}ARROW_D.webp" alt="">
          <img class="fq-pl" src="{SP}TXT_BASE_A01.webp" alt="">
          <img class="fq-ic" src="{SP}ICON_OPTION_ON.webp" alt="">
          <span class="fq-l1" id="mod-imp-select-txt"></span>
          <span class="fq-l2" id="mod-imp-select-sub"></span>
        </button>
        <button type="button" class="fq-row" id="mod-imp-fdump-btn">
          <img class="fq-arw" src="{SP}ARROW_D.webp" alt="">
          <img class="fq-pl" src="{SP}TXT_BASE_A2.webp" alt="">
          <img class="fq-ic" src="{SP}ICON_MDL_OFF.webp" alt="">
          <span class="fq-l1" id="mod-imp-fdump-txt"></span>
        </button>
        <div class="fq-hd"><span id="mod-side-title"></span><span class="fq-cnt" id="mod-pack-count"></span></div>
        <div class="fq-list" id="mod-pack-list"></div>
        <div class="fq-help"><img class="fq-pl" src="{SP}TXT_BASE_A2.webp" alt=""><span class="mod-qm-status" id="mod-imp-status"></span></div>
        <button type="button" class="fq-close" id="mod-imp-close-btn">
          <img class="fq-pl" src="{SP}BTN_LBG_A.webp" alt="">
          <span id="mod-imp-close-txt"></span>
        </button>
      </div>
    </div>
''' + s[b:]

css = '''
  #mod-import-overlay .fq-win{position:absolute;left:470px;top:140px;width:980px;height:840px;background:linear-gradient(180deg,rgba(14,18,28,.95),rgba(8,10,16,.97));overflow:hidden;box-shadow:0 0 70px rgba(0,0,0,.6)}
  #mod-import-overlay .fq-code{position:absolute;right:-60px;top:90px;width:404px;height:546px;background:url(../pv3d/ui/spr/BG03_CODE02.webp) 0 0/100% 100%;opacity:.12}
  #mod-import-overlay .fq-band{position:absolute;left:0;top:0;width:820px;height:92px;background:linear-gradient(90deg,#f39a1d 0,#f0a12c 60%,rgba(243,154,29,0));clip-path:polygon(0 0,100% 0,95% 100%,0 100%)}
  #mod-import-overlay .fq-tic{position:absolute;left:30px;top:6px;height:80px}
  #mod-import-overlay .fq-title{position:absolute;left:150px;top:8px;filter:drop-shadow(3px 3px 0 #784000) drop-shadow(-1px -1px 0 #784000)}
  #mod-import-overlay .fq-sub{position:absolute;left:156px;top:62px}
  #mod-import-overlay .fq-row{position:absolute;left:150px;width:700px;height:100px;border:0;padding:0 0 0 118px;background:transparent;cursor:pointer;display:flex;flex-direction:column;justify-content:center;align-items:flex-start;gap:0;padding-bottom:8px}
  #mod-import-overlay #mod-imp-select-btn{top:150px}
  #mod-import-overlay #mod-imp-fdump-btn{top:262px}
  #mod-import-overlay .fq-row .fq-pl{position:absolute;inset:0;width:100%;height:100%;pointer-events:none}
  #mod-import-overlay .fq-row .fq-ic{position:absolute;left:44px;top:24px;height:52px;pointer-events:none}
  #mod-import-overlay .fq-row .fq-arw{position:absolute;left:-60px;top:30px;width:42px;height:40px;display:none;pointer-events:none}
  #mod-import-overlay .fq-row.sel .fq-arw{display:block}
  #mod-import-overlay .fq-row>span{position:relative;pointer-events:none}
  #mod-import-overlay .fq-row:disabled{opacity:.55}
  #mod-import-overlay .fq-hd{position:absolute;left:150px;top:410px;width:700px;display:flex;align-items:center;gap:16px}
  #mod-import-overlay .fq-hd:after{content:"";flex:1;height:2px;background:rgba(95,242,255,.35)}
  #mod-import-overlay .fq-cnt{display:inline-flex;align-items:center;justify-content:center;min-width:30px;height:30px;border-radius:15px;background:#5ff2ff;padding:0 8px}
  #mod-import-overlay .fq-list{position:absolute;left:150px;top:458px;width:700px;height:186px;overflow-y:auto;display:flex;flex-direction:column;gap:8px}
  #mod-import-overlay .mod-pack-row{position:relative;flex-shrink:0;height:56px;display:flex;align-items:center;gap:12px;padding:0 14px 0 30px;background:url(../pv3d/ui/spr/TXT_BASE_A2.webp) 0 0/100% 100%}
  #mod-import-overlay .mod-pack-name{flex:1;min-width:0;overflow:hidden;white-space:nowrap}
  #mod-import-overlay .mod-pack-tag{flex-shrink:0}
  #mod-import-overlay .mod-pack-del{position:relative;flex-shrink:0;width:150px;height:40px;border:0;padding:0;cursor:pointer;display:flex;align-items:center;justify-content:center;background:url(../pv3d/ui/spr/BTN_SS_B.webp) 0 0/100% 100%}
  #mod-import-overlay .mod-pack-del.armed{background-image:url(../pv3d/ui/spr/BTN_SS_A.webp)}
  #mod-import-overlay .mod-pack-del img{display:none}
  #mod-import-overlay .mod-pack-empty{margin-top:60px;align-self:center}
  #mod-import-overlay .fq-help{position:absolute;left:40px;right:40px;top:660px;height:56px;display:flex;align-items:center;padding-left:34px}
  #mod-import-overlay .fq-help .fq-pl{position:absolute;inset:0;width:100%;height:100%;opacity:.85}
  #mod-import-overlay .fq-help span{position:relative}
  #mod-import-overlay .fq-close{position:absolute;left:640px;top:748px;width:300px;height:70px;border:0;padding:0;background:transparent;cursor:pointer;display:flex;align-items:center;justify-content:center}
  #mod-import-overlay .fq-close .fq-pl{position:absolute;inset:0;width:100%;height:100%}
  #mod-import-overlay .fq-close span{position:relative}
'''
i = s.index('</style>')
s = s[:i] + css + s[i:]

rep('''  function openModImportModal() {
    if (!modImpOverlay) return;
    if (typeof hydrateQmSprites === "function") hydrateQmSprites();
    if (typeof setQmText === "function") {
      setQmText(document.getElementById("mod-imp-title"), "MM+ MOD IMPORT", 32, "#ffffff", 520);
      setQmText(document.getElementById("mod-side-title"), "Imported MM+ Mods", 28, "#ffffff", 480);
      setQmText(document.getElementById("mod-imp-select-txt"), "Select Zip", 26, "#1b2638", 220);
      setQmText(document.getElementById("mod-imp-close-txt"), "Close", 26, "#1b2638", 220);
    }''', '''  // Draws text in F's font (falls back to Rodin if the font is missing).
  function menuText(el, text, px, color, maxw) {
    if (!el) return;
    el.innerHTML = "";
    el.appendChild(c3dText(String(text), px, color, { outline: "rgba(0,0,0,0)", ow: 0, gap: 2, maxw: maxw || 0 }));
  }
  function pickRow(btn) {
    [modImpSelectBtn, document.getElementById("mod-imp-fdump-btn")].forEach(b => {
      if (!b) return;
      const on = b === btn;
      b.classList.toggle("sel", on);
      const pl = b.querySelector(".fq-pl"); if (pl) pl.src = "../pv3d/ui/spr/" + (on ? "TXT_BASE_A01" : "TXT_BASE_A2") + ".webp";
      const ic = b.querySelector(".fq-ic");
      if (ic) ic.src = "../pv3d/ui/spr/" + (b.id === "mod-imp-select-btn" ? "ICON_OPTION_" : "ICON_MDL_") + (on ? "ON" : "OFF") + ".webp";
    });
  }
  if (modImpStatus) {
    // Status messages are set through textContent all over this file, so catch them here.
    Object.defineProperty(modImpStatus, "textContent", {
      configurable: true,
      get() { return this.dataset.txt || ""; },
      set(v) { this.dataset.txt = String(v || ""); menuText(this, this.dataset.txt, 26, "#ffd65a", 820); }
    });
  }
  async function openModImportModal() {
    if (!modImpOverlay) return;
    await c3dAssets();
    menuText(document.getElementById("mod-imp-title"), "MOD IMPORT", 46, "#ffffff");
    menuText(document.getElementById("mod-imp-sub"), "Megamix+ mods & Project DIVA F", 27, "#fff0d7");
    menuText(document.getElementById("mod-imp-select-txt"), "Select Zip", 36, "#ffffff");
    menuText(document.getElementById("mod-imp-select-sub"), "A Megamix+ mod (.zip)", 26, "#aae8f0");
    menuText(document.getElementById("mod-imp-fdump-txt"), "Import Project Diva F Files", 36, "#ffffff");
    menuText(document.getElementById("mod-side-title"), "INSTALLED", 31, "#5ff2ff");
    menuText(document.getElementById("mod-imp-close-txt"), "CLOSE", 36, "#ffffff");
    pickRow(modImpSelectBtn);''')
rep('''    if (modImpStatus) modImpStatus.textContent = "";
    if (modImpSelectBtn) modImpSelectBtn.disabled = false;
    refreshModPacksSidebar();''', '''    if (modImpStatus) modImpStatus.textContent = "Pick a mod .zip to add it.";
    if (modImpSelectBtn) modImpSelectBtn.disabled = false;
    refreshModPacksSidebar();''')

rep('''    if (packs.length === 0) {
      const empty = document.createElement("div");
      empty.className = "mod-pack-empty";
      empty.textContent = "No MM+ mods imported yet.";
      modPackList.appendChild(empty);
      return;
    }''', '''    menuText(document.getElementById("mod-pack-count"), String(packs.length), 26, "#14181f");
    if (packs.length === 0) {
      const empty = document.createElement("div");
      empty.className = "mod-pack-empty";
      menuText(empty, "Nothing imported yet.", 27, "#8a96a8");
      modPackList.appendChild(empty);
      return;
    }''')
rep('''      nameEl.textContent = zipName;
      nameEl.title = zipName;''', '''      const isF = /^Project DIVA F\\b/i.test(zipName);
      menuText(nameEl, isF ? "Project DIVA F" : zipName.replace(/\\.zip$/i, ""), 31, "#ffffff", 400);
      nameEl.title = zipName;
      const tagEl = document.createElement("div");
      tagEl.className = "mod-pack-tag";
      menuText(tagEl, isF ? "F 3D PV" : "MM+ MOD", 25, isF ? "#ffbe5a" : "#96a0b0");''')
rep('''      const lbl = document.createElement("span");
      lbl.textContent = "DELETE";''', '''      const lbl = document.createElement("span");
      const setLbl = (t) => menuText(lbl, t, 26, t === "DELETE" ? "#ff96af" : "#ffffff");
      setLbl("DELETE");''')
rep('''          lbl.textContent = "Confirm?";''', '''          setLbl("SURE?");''')
rep('''              lbl.textContent = "DELETE";''', '''              setLbl("DELETE");''')
rep('''            const sp = b.querySelector("span");
            if (sp) sp.textContent = "DELETE";''', '''            const sp = b.querySelector("span");
            if (sp) menuText(sp, "DELETE", 26, "#ff96af");''')
rep('''      row.appendChild(nameEl);
      row.appendChild(delBtn);''', '''      row.appendChild(nameEl);
      row.appendChild(tagEl);
      row.appendChild(delBtn);''')

rep('''        if (modImpStatus) modImpStatus.textContent = "Pick your Project DIVA F dump folder...";
        br.pickFDumpFolder();''', '''        pickRow(modImpFDumpBtn);
        if (modImpStatus) modImpStatus.textContent = "Pick your Project DIVA F .zip or folder...";
        if (typeof br.pickFDump === "function") br.pickFDump(); else br.pickFDumpFolder();''')
rep('''        if (modImpStatus) modImpStatus.textContent = "Select a Megamix+ mod .zip file...";''', '''        pickRow(modImpSelectBtn);
        if (modImpStatus) modImpStatus.textContent = "Pick a Megamix+ mod .zip...";''')
open(dst, 'w', encoding='utf-8').write(s)
print('ok', len(s))
