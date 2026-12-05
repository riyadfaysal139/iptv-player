package com.minipc.iptv;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

public class CategoryTreeTest {

    private List<Category> flat() {
        List<Category> in = new ArrayList<>();
        in.add(new Category("1", "LIVE | Sports"));
        in.add(new Category("2", "LIVE | News"));
        return in;
    }

    @Test
    public void flatCatalogIsUntouched() {
        List<Category> in = flat();
        assertSame(in, CategoryTree.organise(in));
    }

    @Test
    public void childrenFollowTheirParentAndAreNamed() {
        List<Category> in = new ArrayList<>();
        in.add(new Category("1", "Sports"));
        in.add(new Category("2", "Sports | Football", "1"));
        in.add(new Category("3", "News"));
        in.add(new Category("4", "Sports | Cricket", "1"));
        List<Category> out = CategoryTree.organise(in);
        assertEquals("Sports", out.get(0).name);
        assertEquals("Sports · Sports | Football", out.get(1).name);
        assertEquals("Sports · Sports | Cricket", out.get(2).name);
        assertEquals("News", out.get(3).name);
        assertEquals("2", out.get(1).id);
    }

    @Test
    public void orphanedChildrenAreKept() {
        List<Category> in = new ArrayList<>();
        in.add(new Category("1", "Group"));
        in.add(new Category("2", "Lost", "missing"));
        List<Category> out = CategoryTree.organise(in);
        assertEquals(2, out.size());
        assertEquals("Lost", out.get(1).name);
    }
}
