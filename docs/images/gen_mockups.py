"""Draws the README watch mockups from the real layout, colors and icons. Needs google-chrome.
Run: python3 docs/images/gen_mockups.py"""
import re, math, subprocess, os
HERE = os.path.dirname(os.path.abspath(__file__))
RES = os.path.join(HERE, '../../wear/src/main/res')
col = dict(re.findall(r'<color name="(\w+)">(#\w+)</color>', open(f'{RES}/values/colors.xml').read()))
def c(n): v = col[n]; return '#' + v[-6:]

def icon(name, size, color='#000'):
    s = open(f'{RES}/drawable/{name}.xml').read()
    vw = float(re.search(r'viewportWidth="([\d.]+)"', s).group(1))
    out = []
    for p in re.findall(r'<path(.*?)/>', s, re.S):
        a = dict(re.findall(r'android:(\w+)="([^"]*)"', p))
        d = a['pathData']
        if 'strokeColor' in a:
            sc = color if color else a['strokeColor']
            out.append(f'<path d="{d}" fill="none" stroke="{sc}" stroke-width="{a.get("strokeWidth","1")}" stroke-linecap="{a.get("strokeLineCap","butt")}" stroke-linejoin="{a.get("strokeLineJoin","miter")}"/>')
        else:
            fc = a.get('fillColor', '#000')
            if fc.startswith('@color/'): fc = c(fc[7:])
            out.append(f'<path d="{d}" fill="{color or fc}"/>')
    k = size / vw
    return lambda x, y: f'<g transform="translate({x - size/2},{y - size/2}) scale({k})">{"".join(out)}</g>'

def shutter_bg(x, y, r, ring='#555555', inner='#FFFFFF'):
    return f'<circle cx="{x}" cy="{y}" r="{r}" fill="{ring}"/><circle cx="{x}" cy="{y}" r="{r-5}" fill="{inner}"/>'

def badge(x, y, text):
    st = 'font:bold 14px Roboto,Arial,sans-serif;text-anchor:end'
    return (f'<text x="{x}" y="{y}" style="{st}" fill="none" stroke="#000" stroke-width="3" stroke-linejoin="round">{text}</text>'
            f'<text x="{x}" y="{y}" style="{st}" fill="#fff">{text}</text>')

# id: (angle, size, padding, icon)
BTNS = {
    'help': (60, 34, 5, 'ic_help'), 'pinch': (300, 34, 6, 'ic_pinch'), 'video': (90, 48, 8, 'ic_videocam'),
    'burst': (120, 34, 5, 'ic_burst'), 'flash': (150, 40, 8, 'ic_flash'), 'switch': (180, 40, 8, 'ic_flip_camera'),
    'timer': (210, 40, 8, 'ic_timer'), 'preview': (240, 34, 5, 'ic_preview'), 'camera': (270, 48, 8, 'ic_camera'),
}
ON = {'help': 'btn_help', 'pinch': 'btn_pinch_on', 'video': 'btn_video', 'burst': 'btn_burst', 'flash': 'btn_flash',
      'switch': 'btn_switch', 'timer': 'btn_timer', 'preview': 'btn_preview', 'camera': 'btn_camera'}

def watch(state, scale=2, case=True):
    """state: dict of button -> 'on'|'off'|'disabled'|'snap'|'snapoff'|'pause'|'resume', plus shutter, status, timer badge."""
    s = []
    for b, (ang, size, pad, ic) in BTNS.items():
        a = math.radians(ang)
        x, y = 120 + 85 * math.sin(a), 120 - 85 * math.cos(a)
        st = state.get(b, 'on' if b in ('help', 'video', 'switch', 'camera') else 'off')
        r = size / 2
        if st == 'snap':
            s.append(shutter_bg(x, y, r)); continue
        if st in ('pause', 'resume'):
            s.append(f'<circle cx="{x}" cy="{y}" r="{r}" fill="{c("btn_shutter")}"/>')
            s.append(icon('ic_pause' if st == 'pause' else 'ic_play', 24, '#000' if st == 'pause' else c('shutter_record'))(x, y)); continue
        if st == 'snapoff':
            s.append(shutter_bg(x, y, r, ring='#222222', inner=c('btn_disabled'))); continue
        fill = {'on': c(ON[b]), 'off': c('btn_off'), 'disabled': c('btn_disabled')}[st]
        s.append(f'<circle cx="{x}" cy="{y}" r="{r}" fill="{fill}"/>')
        s.append(icon(ic, min(24, size - 2 * pad), c('icon_disabled') if st == 'disabled' else '#000')(x, y))
        if b == 'timer' and state.get('timer_badge'):
            s.append(badge(x + r, y + r, state['timer_badge']))
    sh = state.get('shutter', 'photo')
    if sh == 'cancel':
        s.append(shutter_bg(120, 120, 35, inner=c('btn_cancel'))); s.append(icon('ic_shutter_cancel', 28, '#fff')(120, 120))
    else:
        s.append(shutter_bg(120, 120, 35))
        if sh in ('record', 'stop'):
            s.append(icon('ic_shutter_' + sh, 28, None)(120, 120))
    conn = state.get('conn', 'Connected to A35')
    pw = len(conn) * 6.1 + 24
    s.append(f'<rect x="{120-pw/2}" y="8" width="{pw}" height="21" rx="10.5" fill="#4CAF50" fill-opacity="0.15" stroke="#4CAF50" stroke-opacity="0.25" stroke-width="0.5"/>')
    s.append(f'<text x="120" y="22.5" style="font:500 11px Roboto,Arial,sans-serif;letter-spacing:0.4px;text-anchor:middle" fill="{c("on_surface")}">{conn}</text>')
    s.append(f'<text x="120" y="63" style="font:300 22px Roboto,Arial,sans-serif;letter-spacing:1.1px;text-anchor:middle" fill="{c("on_surface_variant")}">{state.get("status","Ready")}</text>')
    body = f'<defs><clipPath id="scr"><circle cx="120" cy="120" r="120"/></clipPath></defs><g clip-path="url(#scr)"><rect width="240" height="240" fill="#000"/>{"".join(s)}</g>'
    if case:
        m = 22
        frame = (f'<defs><linearGradient id="cs" x1="0" y1="0" x2="1" y2="1"><stop offset="0" stop-color="#5a5a5e"/><stop offset="0.5" stop-color="#2a2a2d"/><stop offset="1" stop-color="#4a4a4e"/></linearGradient></defs>'
                 f'<circle cx="120" cy="120" r="{120+m}" fill="url(#cs)"/><circle cx="120" cy="120" r="{120+m-6}" fill="#111"/>')
        return f'<svg xmlns="http://www.w3.org/2000/svg" width="{(240+2*m)*scale}" height="{(240+2*m)*scale}" viewBox="{-m} {-m} {240+2*m} {240+2*m}">{frame}{body}</svg>'
    return f'<svg xmlns="http://www.w3.org/2000/svg" width="{240*scale}" height="{240*scale}" viewBox="0 0 240 240">{body}</svg>'

SCREENS = {
    'remote-photo': dict(pinch='on', status='Ready'),
    'remote-countdown': dict(pinch='on', timer='on', timer_badge='3', shutter='cancel', status='2'),
    'remote-recording': dict(pinch='on', flash='on', burst='pause', preview='snap', shutter='stop', status='\u25CF REC 00:12'),
}
def render(name, svg, w, h):
    html = f'<html><body style="margin:0;background:transparent">{svg}</body></html>'
    html_path = os.path.join(HERE, f'{name}.html')
    open(html_path, 'w').write(html)
    subprocess.run(['google-chrome', '--headless=new', '--disable-gpu', '--hide-scrollbars', '--default-background-color=00000000',
                    f'--window-size={w},{h}', f'--screenshot={HERE}/{name}.png', f'file://{html_path}'],
                   capture_output=True)
    os.remove(html_path)
for n, st in SCREENS.items():
    render(n, watch(st), 568, 568)

