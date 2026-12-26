# SPDX-License-Identifier: AGPL-3.0-or-later
"""The stand-in's screens of version 0.2.x that are different now. An update starts from them."""


class OldLook:
    def draw_old_drawer(self):
        self.node("+ New tab", self.new_tab)
        self.node("Locations & access…", lambda: self.show("locations"))
        for number, address in enumerate(self.tabs):
            self.node(f"{number + 1}. {address.rpartition('/')[2]}" + ("  ●" if number == self.active else ""), lambda number=number: self.switch(number))

    def draw_old_selected(self):
        if self.selected:
            self.node(f"{len(self.selected)} selected", x=0, y=2650, width=300)
            for i, (name, act) in enumerate((("Copy", lambda: self.ask_transfer("Copy")), ("Move", lambda: self.ask_transfer("Move")),
                                             ("Delete", lambda: self.show("delete")), ("More", lambda: self.show("selection")),
                                             ("Clear selection", self.selected.clear))):
                self.node(name, act, x=400 + 200 * i, y=2650, width=180)

    def draw_locations(self):
        for address, name in self.marks():
            self.node(name, lambda address=address: (self.move_to(address), self.show()))
        for group in ("Storage access", "Remote", "Drafts"):
            self.draw_group(group)

    def draw_view(self):
        for group in ("View", "Editor", "Copy and move", "Cache", "About"):
            self.draw_group(group)

    def ask_transfer(self, verb):
        self.goal = next((address for address in self.tabs if address != self.here), None)
        self.show("transfer", verb)

    def draw_transfer(self, verb):
        what = f'"{self.selected[0]}"' if len(self.selected) == 1 else f"{len(self.selected)} items"
        self.node(f"{verb} {what}")
        for address in dict.fromkeys(address for address in self.tabs if address != self.here):
            self.choice(address, address == self.goal, lambda address=address: setattr(self, "goal", address))
        self.node("Cancel", self.show, x=200, width=300)
        self.node(verb, lambda: (self.show(), self.start_job(verb, list(self.selected), self.goal)), x=800, y=self.y, width=300)
