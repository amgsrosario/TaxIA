#!/usr/bin/env python3
"""KF-CAP-01 — fonte simulada local das FAQ (conteúdo fictício, só ensaio).

Serve, em 127.0.0.1, as páginas de ensaio de examples/kf-cap-01/fonte-simulada com os caminhos da fonte real, para que
a recolha percorra o circuito real (lista de anfitriões, prefixo, análise, deduplicação) sem qualquer pedido externo.

Estados:
  1 — inicial: três categorias (Dedução, Taxas, Faturação);
  2 — alterado: na categoria Taxas, a FAQ 4001 muda de resposta, a 4003 deixa de aparecer, a 4005 é nova.
Controlo (só local): GET /__estado devolve o estado; POST /__estado/<n> muda-o.
Uso: python3 -I fonte_simulada.py [porta]   (omissão 18096)
"""
import http.server
import pathlib
import sys
import threading

HERE = pathlib.Path(__file__).resolve().parent
PAGES = HERE.parent.parent / "examples" / "kf-cap-01" / "fonte-simulada"
PREFIX = "/pt/apoio_contribuinte/questoes_frequentes"
PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 18096
BASE = f"http://127.0.0.1:{PORT}"
ROUTES = {
    1: {PREFIX + "/Pages/faqs.aspx": "index.html",
        PREFIX + "/pages/faqs-90001.aspx": "categoria-deducao.html",
        PREFIX + "/pages/faqs-90002.aspx": "categoria-taxas.html",
        PREFIX + "/pages/faqs-90004.aspx": "categoria-faturacao.html"},
}
ROUTES[2] = dict(ROUTES[1], **{PREFIX + "/pages/faqs-90002.aspx": "categoria-taxas-v2.html"})
state = {"n": 1}
lock = threading.Lock()


class Handler(http.server.BaseHTTPRequestHandler):
    server_version = "KF-CAP-01-fonte-simulada/1"

    def _send(self, code, body, ctype="text/plain; charset=utf-8"):
        data = body.encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("X-Fonte", "SIMULADA")
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        if self.path == "/__estado":
            return self._send(200, str(state["n"]))
        with lock:
            name = ROUTES[state["n"]].get(self.path.split("?")[0])
        if name is None:
            return self._send(404, "não existe na fonte simulada")
        html = (PAGES / name).read_text(encoding="utf-8").replace("BASE_URL", BASE)
        return self._send(200, html, "text/html; charset=utf-8")

    def do_POST(self):
        parts = self.path.strip("/").split("/")
        if len(parts) == 2 and parts[0] == "__estado" and parts[1] in ("1", "2"):
            with lock:
                state["n"] = int(parts[1])
            return self._send(200, str(state["n"]))
        return self._send(404, "operação desconhecida")

    def log_message(self, fmt, *args):
        sys.stderr.write("[fonte-simulada estado=%d] %s\n" % (state["n"], fmt % args))


if __name__ == "__main__":
    httpd = http.server.ThreadingHTTPServer(("127.0.0.1", PORT), Handler)
    sys.stderr.write(f"fonte simulada (FICTÍCIA) em {BASE}{PREFIX}/Pages/faqs.aspx — estado 1\n")
    httpd.serve_forever()
