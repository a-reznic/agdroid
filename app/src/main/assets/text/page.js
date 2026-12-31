// Текстовая страница: строки, поиск, подсветка кода, цвета ANSI, диффы и слежение за логом. Вызывает TextController.
var T='',R=[],H=[],Q='',cur=0,n=0,follow=false,touch=0,K='',B=[],S=[],G=[],bc=-1;
var CLS={'+':'da','-':'dd','h':'dh','\\':'dn'};
var HL_MAX=256*1024,RUNS_MAX=100000,BIG=5000; // больше — без цветов: разметка тормозила бы страницу
function cls(i){return ((CLS[K.charAt(i)]||'')+(bc>=0&&i>=B[bc][0]&&i<=B[bc][1]?' chg':'')).trim()}
function esc(s){return s.replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;')}
function rx(q){return new RegExp(q.replace(/[.*+?^${}()|[\]\\]/g,'\\$&'),'gi')}
/** Разметка по строкам: span, открытый на одной строке, продолжается на следующей. */
function byLine(html){var out=[],open=[],row='',re=/<span [^>]*>|<\/span>|\n|[^<\n]+/g,m;
 while((m=re.exec(html))){var t=m[0];
  if(t==='\n'){out.push(row+'</span>'.repeat(open.length));row=open.join('');continue}
  if(t==='</span>')open.pop();else if(t.charAt(0)==='<')open.push(t);
  row+=t}
 out.push(row+'</span>'.repeat(open.length));return out}
function code(text,lang){
 if(lang&&typeof hljs!=='undefined'&&hljs.getLanguage(lang))try{return byLine(hljs.highlight(text,{language:lang,ignoreIllegals:true}).value)}catch(_){}
 return text.split('\n').map(esc)}
/** Дифф: у каждого файла своя подсветка; старая и новая стороны куска разбираются отдельно, иначе код рвётся. */
function diffRows(){var out=R.map(esc),plain=T.length>HL_MAX;
 for(var i=0,f=-1;i<R.length;){while(f+1<S.length&&S[f+1]<=i)f++;
  if(!CLS[K.charAt(i)]&&K.charAt(i)!==' '||K.charAt(i)==='h'){i++;continue}
  var end=i;while(end<R.length&&K.charAt(end)!=='h')end++;
  ['-','+'].forEach(function(side){var at=[];for(var j=i;j<end;j++)if(K.charAt(j)===side||K.charAt(j)===' ')at.push(j);
   if(!at.length)return;
   var rows=code(at.map(function(j){return R[j].slice(1)}).join('\n'),plain?null:G[f]);
   at.forEach(function(j,k){out[j]='<span class="mk">'+esc(R[j].charAt(0))+'</span>'+(rows[k]||'')})});
  i=end}
 return out}
/** Совпадения поверх разметки: mark закрывается перед тегом и открывается после него. */
function marked(h,l,r){var hits=[],m;r.lastIndex=0;
 while((m=r.exec(l))){if(!m[0].length){r.lastIndex++;continue}hits.push([m.index,m.index+m[0].length])}
 if(!hits.length)return h;
 var o='',p=0,k=0,on=false,first=n+1;
 h.replace(/<[^>]*>|&[#\w]+;|[^<&]/g,function(t){
  if(t.charAt(0)==='<'){o+=on?'</mark>'+t+'<mark class="m'+(first+k)+'">':t;return ''}
  if(k<hits.length&&p===hits[k][0]){o+='<mark class="m'+(first+k)+'">';on=true}
  o+=t;p++;
  if(on&&p===hits[k][1]){o+='</mark>';on=false;k++}
  return ''});
 n+=hits.length;return o}
function render(){var r=Q?rx(Q):null;n=0;
 document.getElementById('t').innerHTML=H.map(function(h,i){return '<div id="L'+(i+1)+'" class="'+cls(i)+'">'+(r?marked(h,R[i],r):h)+'</div>'}).join('');
 if(cur>n)cur=n;if(n&&!cur)cur=1;mark(false)}
function mark(scroll){document.querySelectorAll('mark.cur').forEach(function(e){e.classList.remove('cur')});if(!cur)return;
 var es=document.querySelectorAll('mark.m'+cur);es.forEach(function(e){e.classList.add('cur')});
 if(scroll&&es.length)es[0].scrollIntoView({block:'center',inline:'center'})}
function bottom(){window.scrollTo(0,document.documentElement.scrollHeight)}
/** numbers — показывать номера строк: у лога и разложенных записей они не совпали бы с файлом. */
function agUpdate(t,lang,numbers){var y=window.scrollY,a=ansi(t);T=a.plain;R=T.split('\n');if(T.endsWith('\n'))R.pop();
 if(K)H=diffRows();
 else if(a.runs&&a.runs.length<=RUNS_MAX)H=byLine(a.runs.map(function(r){var s=r.style,c=(s.fg?'color:'+s.fg+';':'')+(s.bg?'background:'+s.bg+';':'')+(s.bold?'font-weight:bold':'');
  return c?'<span style="'+c+'">'+esc(r.text)+'</span>':esc(r.text)}).join(''));
 else H=code(T,!a.runs&&T.length<=HL_MAX?lang:null);
 H.length=R.length; // после последнего перевода строки остаётся пустая
 document.body.classList.toggle('num',!!numbers);document.body.style.setProperty('--digits',String(R.length).length);
 document.body.classList.toggle('big',R.length>BIG);document.body.style.setProperty('--cols',R.length>BIG?R.reduce(function(w,l){return Math.max(w,l.length)},0):0);
 render();if(follow)bottom();else window.scrollTo(window.scrollX,y);return [cur,n]}
function agTheme(css){document.getElementById('agterm-theme').textContent=css}
function agSearch(q){Q=q;cur=q?1:0;render();if(n){follow=false;mark(true)}return [cur,n]}
function agStep(f){if(!n)return [0,0];cur=f?cur%n+1:(cur-2+n)%n+1;follow=false;mark(true);return [cur,n]}
function agWrap(w){document.body.classList.toggle('wrap',w);if(follow)bottom()}
function agFollow(f){follow=f;if(f)bottom()}
function agTable(t){document.body.classList.toggle('table',t)}
/** k — вид каждой строки, b — блоки изменений, s — первые строки файлов, g — язык каждого файла, one — изменения одного файла: номера строк его. */
function agDiff(k,b,s,g,one){if(!one||bc>=b.length)bc=-1;K=k;B=b;S=s;G=g;document.body.classList.toggle('file',!!one)}
function top0(i){var e=document.getElementById('L'+(i+1));return e?e.getBoundingClientRect().top+scrollY:0}
function shown(b){var t=top0(b[0]),e=top0(b[1])+20;return e>scrollY&&t<scrollY+innerHeight}
function fileOf(i){var f=0;for(var j=0;j<S.length;j++)if(S[j]<=i)f=j+1;return f}
function paint(){for(var i=0;i<B.length;i++)for(var l=B[i][0];l<=B[i][1];l++){var e=document.getElementById('L'+(l+1));if(e)e.className=cls(l)}}
function agChange(f){var c=B.length;if(!c)return [0,0];
 if(bc>=0&&shown(B[bc]))bc=(bc+(f?1:c-1))%c;else{var below=-1;for(var i=0;i<c;i++)if(top0(B[i][0])>=scrollY){below=i;break}
  if(f)bc=below<0?0:below;else{bc=(below<0?c:below)-1;if(bc<0)bc=c-1}}
 paint();follow=false;var t=top0(B[bc][0]);if(t<scrollY||t+20>scrollY+innerHeight)window.scrollTo(scrollX,t-innerHeight/3);
 return [bc+1,fileOf(B[bc][0])]}
function agFile(i){var t=top0(S[i]);follow=false;window.scrollTo(0,t-4)}
function agLine(l){var e=document.getElementById('L'+l);if(e){e.className='jump';e.scrollIntoView({block:'center'})}}
addEventListener('touchstart',function(){touch=Date.now()+1e9},{passive:true});
addEventListener('touchend',function(){touch=Date.now()+700},{passive:true});
addEventListener('scroll',function(){if(Date.now()>touch)return;var at=innerHeight+scrollY>=document.documentElement.scrollHeight-4;
 if(at!==follow){follow=at;Agdroid.scrolled(at)}},{passive:true});

// Ниже — разбор цветов ANSI из agterm (Resources/markdown/text.js), без изменений. Лицензия: markdown/agterm-render.LICENSE.
// escapes are dropped by the grammar of TerminalText.strippingEscapes, so the Swift side reads a diff's headers
// the same way; an unfinished sequence at the end of a growing file is dropped and reparsed with the next read
function ansi(value) {
  if (!value.includes('\x1b')) return { plain: value, runs: null };
  const runs = [];
  let style = {};
  let start = 0;
  const take = (end) => {
    if (end > start) runs.push({ text: value.slice(start, end), style });
  };
  for (let at = value.indexOf('\x1b'); at >= 0; at = value.indexOf('\x1b', start)) {
    take(at);
    const kind = value.charCodeAt(at + 1);
    let end = at + 2;
    if (kind === 0x5b) {
      while (end < value.length && !(value.charCodeAt(end) >= 0x40 && value.charCodeAt(end) <= 0x7e)) end += 1;
      // a private marker (`ESC[>4;1m`, modifyOtherKeys) makes it something other than SGR
      if (value[end] === 'm' && !/^[<=>?]/.test(value.slice(at + 2, end))) style = sgr(style, value.slice(at + 2, end));
      end += 1;
    } else if (kind === 0x5d) {
      while (end < value.length && value.charCodeAt(end) !== 0x07 && value.charCodeAt(end) !== 0x1b) end += 1;
      end += value.charCodeAt(end) === 0x1b ? 2 : 1;
    } else if (kind === 0x50 || kind === 0x58 || kind === 0x5e || kind === 0x5f) {
      // DCS, SOS, PM and APC end only at ESC \; a tmux passthrough doubles every ESC inside it
      while (end < value.length && !(value[end] === '\x1b' && value[end + 1] === '\\')) {
        end += value[end] === '\x1b' && value[end + 1] === '\x1b' ? 2 : 1;
      }
      end += 2;
    } else if (kind >= 0x20 && kind <= 0x2f) {
      while (end < value.length && value.charCodeAt(end) >= 0x20 && value.charCodeAt(end) <= 0x2f) end += 1;
      end += 1;
    }
    start = Math.min(end, value.length);
  }
  take(value.length);
  return { plain: runs.map((run) => run.text).join(''), runs };
}

// a style is { fg, bg, bold }, colors as CSS values built here from numbers only
function sgr(style, params) {
  const next = { ...style };
  const codes = params.split(';');
  // [5, n] or [2, r, g, b]; the colon form may put a color space id before r, g, b
  const extended = (args) => (args[0] === 5 ? indexed(args[1]) : args[0] === 2 ? rgb(...args.slice(-3)) : undefined);
  const setColor = (n, color) => { if (color) next[n === 38 ? 'fg' : 'bg'] = color; };
  for (let at = 0; at < codes.length; at += 1) {
    // colon subparameters belong to one attribute, so their zeros are never resets
    const [first, ...sub] = codes[at].split(':').map(Number);
    const n = first || 0;
    if (sub.length) {
      if (n === 38 || n === 48) setColor(n, extended(sub));
      continue;
    }
    if (n === 0) { delete next.fg; delete next.bg; delete next.bold; }
    else if (n === 1) next.bold = true;
    else if (n === 22) delete next.bold;
    else if (n >= 30 && n <= 37) next.fg = indexed(n - 30);
    else if (n >= 90 && n <= 97) next.fg = indexed(n - 82);
    else if (n === 39) delete next.fg;
    else if (n >= 40 && n <= 47) next.bg = indexed(n - 40);
    else if (n >= 100 && n <= 107) next.bg = indexed(n - 92);
    else if (n === 49) delete next.bg;
    else if (n === 38 || n === 48) {
      const selector = Number(codes[at + 1]);
      const used = selector === 5 ? 2 : selector === 2 ? 4 : codes.length;
      setColor(n, extended(codes.slice(at + 1, at + 1 + used).map(Number)));
      at += used;
    }
  }
  return next;
}

// the theme's 16 colors when it supplies them, xterm's otherwise; 16 to 255 are xterm's cube and gray ramp
function indexed(n) {
  const xterm = ['#000000', '#cd0000', '#00cd00', '#cdcd00', '#0000ee', '#cd00cd', '#00cdcd', '#e5e5e5',
    '#7f7f7f', '#ff0000', '#00ff00', '#ffff00', '#5c5cff', '#ff00ff', '#00ffff', '#ffffff'];
  if (!Number.isInteger(n) || n < 0 || n > 255) return undefined;
  if (n < 16) return `var(--agterm-color-${n}, ${xterm[n]})`;
  if (n >= 232) return rgb(8 + (n - 232) * 10, 8 + (n - 232) * 10, 8 + (n - 232) * 10);
  const level = (v) => (v ? 55 + v * 40 : 0);
  return rgb(level(Math.floor((n - 16) / 36)), level(Math.floor((n - 16) / 6) % 6), level((n - 16) % 6));
}

function rgb(r, g, b) {
  const ok = [r, g, b].every((v) => Number.isInteger(v) && v >= 0 && v <= 255);
  return ok ? `rgb(${r}, ${g}, ${b})` : undefined;
}

