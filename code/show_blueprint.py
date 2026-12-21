"""Open the native 3D blueprint window (PyVista). Double-click the desktop launcher,
or run: python show_blueprint.py   (add --headless to just save a screenshot)."""
import sys
from blueprint import Blueprint


def demo():
    bp = Blueprint()
    bp.box((0, 0, 0), (6, 4, 6), "stone_bricks", hollow=True)
    bp.clear((1, 1, 1), (5, 3, 5))
    bp.door((3, 1, 0))
    bp.set((1, 3, 0), "glass")
    bp.set((5, 3, 0), "glass")
    return bp


if __name__ == "__main__":
    bp = demo()
    if "--headless" in sys.argv:
        bp.view3d(off_screen=True, screenshot="C:/Users/user/prism/mc/view3d_test.png")
        print("headless screenshot -> view3d_test.png")
    else:
        bp.view3d()   # blocking interactive desktop window
