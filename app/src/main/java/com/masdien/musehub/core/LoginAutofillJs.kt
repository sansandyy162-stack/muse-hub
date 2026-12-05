package com.masdien.musehub.core

import org.json.JSONObject

/**
 * Auto-fill email di halaman login muse.ai + lanjut ke halaman
 * verifikasi OTP (v1.0.3).
 *
 * Alur: dialog tambah akun menyimpan email ([AccountStore.setEmail]);
 * begitu sesi akun baru dibuka dan halaman login tampil,
 * [ChatActivity] mengevaluasi JS dari [build] di `onPageFinished`.
 * JS mengisi field email lalu mengklik tombol Continue — sesudah itu
 * halaman verifikasi OTP tampil dan **kode OTP tetap diketik manual
 * oleh user** (bukan bagian file ini).
 *
 * JS-nya defensif:
 * - Poll tiap 500 ms (maks 20x ≈ 10 dtk) sampai field email ketemu —
 *   form login SPA bisa render telat sesudah `onPageFinished`.
 * - Hanya mengisi bila field KOSONG. Kalau sudah ada isian lain
 *   (user sedang mengetik / email berbeda), jangan timpa dan jangan
 *   klik — berhenti diam-diam.
 * - Isi via native setter + dispatch event `input`/`change` (form
 *   React controlled tidak merespons `input.value = ...` biasa).
 * - Klik tombol Continue HANYA sesudah kita yang mengisi (atau field
 *   sudah berisi email yang sama). Jeda 400 ms antara isi dan klik
 *   supaya state React sempat ter-update.
 * - Kalau field/tombol tidak ketemu (selector login berubah, halaman
 *   OTP, iframe) → berhenti diam-diam, halaman dibiarkan untuk input
 *   manual. Tanpa crash, tanpa loop injeksi: flag
 *   `window.__museHubAutofillDone` sekali per dokumen.
 *
 * Batasan jujur: DOM halaman login muse.ai tidak bisa diverifikasi
 * dari VM (muse.ai diblokir) — selector di bawah mencakup pola umum
 * (type=email, name=email, autocomplete, placeholder, form fallback)
 * dan tombol (type=submit, teks Continue/Lanjutkan/Masuk/Next).
 * Kalau format halaman live ternyata berbeda, halaman dibiarkan
 * manual — itu sinyal untuk perbaikan lanjutan, bukan error.
 */
object LoginAutofillJs {

    /** Bangun JS autofill untuk [email] (di-JSON-escape, aman disisipkan). */
    fun build(email: String): String {
        val quotedEmail = JSONObject.quote(email)
        return """(function(){if(window.__museHubAutofillDone)return;var EMAIL=$quotedEmail;var tries=0;function visible(el){if(!el)return false;try{var r=el.getClientRects();return r&&r.length>0;}catch(e){return false;}}function findEmail(){var sels=['input[type="email"]','input[name="email"]','input[autocomplete="email"]','input[autocomplete="username"]','input[placeholder*="email" i]','input[placeholder*="Email"]'];for(var i=0;i<sels.length;i++){try{var els=document.querySelectorAll(sels[i]);for(var j=0;j<els.length;j++){if(visible(els[j]))return els[j];}}catch(e){}}try{var form=document.querySelector('form');if(form){var ins=form.querySelectorAll('input');for(var k=0;k<ins.length;k++){var t=(ins[k].type||'').toLowerCase();if(t==='hidden'||t==='password'||t==='checkbox'||t==='submit'||t==='button')continue;if(visible(ins[k]))return ins[k];}}}catch(e2){}return null;}function findSubmit(emailInput){var cands=[];try{var form=emailInput?emailInput.form:null;if(form){var bs=form.querySelectorAll('button[type="submit"],input[type="submit"]');for(var i=0;i<bs.length;i++)cands.push(bs[i]);}}catch(e){}try{var all=document.querySelectorAll('button');for(var j=0;j<all.length;j++){var txt=(all[j].textContent||'').trim().toLowerCase();if(/continue|lanjutkan|masuk|sign in|log in|next|berikut/.test(txt)&&visible(all[j]))cands.push(all[j]);}}catch(e2){}for(var k=0;k<cands.length;k++){if(visible(cands[k]))return cands[k];}return null;}function fill(el){try{var setter=Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype,'value').set;setter.call(el,EMAIL);}catch(e){try{el.value=EMAIL;}catch(e2){return false;}}try{el.dispatchEvent(new Event('input',{bubbles:true}));el.dispatchEvent(new Event('change',{bubbles:true}));}catch(e3){}return true;}var timer=setInterval(function(){if(window.__museHubAutofillDone){clearInterval(timer);return;}tries++;if(tries>20){clearInterval(timer);return;}var input=findEmail();if(!input)return;var cur=(input.value||'').trim();if(cur!==''&&cur.toLowerCase()!==EMAIL.toLowerCase()){window.__museHubAutofillDone=true;clearInterval(timer);return;}if(cur===''){if(!fill(input))return;}setTimeout(function(){if(window.__museHubAutofillDone)return;var btn=findSubmit(input);if(btn){window.__museHubAutofillDone=true;clearInterval(timer);try{btn.click();}catch(e){}}},400);},500);})();"""
    }
}
