/*-
 * #%L
 * TrakEM2 plugin for ImageJ.
 * %%
 * Copyright (C) 2005 - 2025 Albert Cardona, Stephan Saalfeld and others.
 * %%
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 * 
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 * 
 * You should have received a copy of the GNU General Public
 * License along with this program.  If not, see
 * <http://www.gnu.org/licenses/gpl-3.0.html>.
 * #L%
 */
package mpicbg.trakem2.align.concurrent;

import ini.trakem2.display.Layer;
import ini.trakem2.display.Patch;
import ini.trakem2.utils.Filter;
import java.awt.Rectangle;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.concurrent.Callable;

import mpicbg.ij.blockmatching.BlockMatching;
import mpicbg.models.AbstractModel;
import mpicbg.models.ErrorStatistic;
import mpicbg.models.InvertibleCoordinateTransform;
import mpicbg.models.Point;
import mpicbg.models.PointMatch;
import mpicbg.trakem2.align.ElasticLayerAlignment;
import mpicbg.trakem2.align.Util;
import mpicbg.trakem2.util.Triple;

/**
 *
 */
public class BlockMatchPairCallable implements
        Callable<BlockMatchPairCallable.BlockMatchResults>, Serializable
{

    public static class BlockMatchResults implements Serializable
    {
        public Collection<? extends Point> v1, v2;
        public final Collection<PointMatch> pm12, pm21;
        public final boolean layer1Fixed, layer2Fixed;
        public final Triple<Integer, Integer, AbstractModel<?>> pair;

        public BlockMatchResults(final Collection<? extends Point> v1,
                                 final Collection<? extends Point> v2,
                                 final Collection<PointMatch> pm12,
                                 final Collection<PointMatch> pm21,
                                 final boolean layer1Fixed,
                                 final boolean layer2Fixed,
                                 final Triple<Integer, Integer, AbstractModel<?>> pair)
        {
            this.v1 = v1;
            this.v2 = v2;
            this.pm12 = pm12;
            this.pm21 = pm21;
            this.layer1Fixed = layer1Fixed;
            this.layer2Fixed = layer2Fixed;
            this.pair = pair;
        }
    }

    private final Layer layer1, layer2;
    private final boolean layer1Fixed, layer2Fixed;
    private final Filter<Patch> filter;
    private final ElasticLayerAlignment.Param param;
    private final Collection<? extends Point> v1, v2;
    private final Rectangle box;
    private final Triple<Integer, Integer, AbstractModel<?>> pair;
    /** shared prepared layer images; null to render and prepare in {@link #call()} */
    private final transient BlockMatchingImageCache imageCache;
    /** threads for the block search inside this pair; 1 when pairs run in parallel */
    private final int numThreads;


    public BlockMatchPairCallable(final Triple<Integer, Integer, AbstractModel<?>> pair,
                                  final List<Layer> layerRange,
                                  final boolean layer1Fixed,
                                  final boolean layer2Fixed,
                                  final Filter<Patch> filter,
                                  final ElasticLayerAlignment.Param param,
                                  final Collection< ? extends Point > sourcePoints1,
                                  final Collection< ? extends Point > sourcePoints2,
                                  final Rectangle box)
    {
        this(pair, layerRange, layer1Fixed, layer2Fixed, filter, param, sourcePoints1, sourcePoints2, box,
                null, Runtime.getRuntime().availableProcessors());
    }

    /**
     * @param imageCache prepared layer images shared between pairs; this pair
     *     calls {@link BlockMatchingImageCache#release(int)} for both of its
     *     layers when done.  Null renders and prepares both layers here.
     * @param numThreads threads for the block search within this pair; pass 1
     *     when many pairs run in parallel, to avoid nested thread pools
     */
    public BlockMatchPairCallable(final Triple<Integer, Integer, AbstractModel<?>> pair,
                                  final List<Layer> layerRange,
                                  final boolean layer1Fixed,
                                  final boolean layer2Fixed,
                                  final Filter<Patch> filter,
                                  final ElasticLayerAlignment.Param param,
                                  final Collection< ? extends Point > sourcePoints1,
                                  final Collection< ? extends Point > sourcePoints2,
                                  final Rectangle box,
                                  final BlockMatchingImageCache imageCache,
                                  final int numThreads)
    {
        this.imageCache = imageCache;
        this.numThreads = numThreads;
        this.pair = pair;
        layer1 = layerRange.get(pair.a);
        layer2 = layerRange.get(pair.b);
        this.layer1Fixed = layer1Fixed;
        this.layer2Fixed = layer2Fixed;
        this.filter = filter;
        this.param = param;
        v1 = sourcePoints1;
        v2 = sourcePoints2;
        this.box = box;
    }

    @Override
    public BlockMatchResults call() throws Exception
    {
        try
        {
            return match();
        }
        finally
        {
            if ( imageCache != null )
            {
                imageCache.release( pair.a );
                imageCache.release( pair.b );
            }
        }
    }

    private BlockMatchResults match() throws Exception
    {
        final ArrayList< PointMatch > pm12 = new ArrayList< PointMatch >();
        final ArrayList< PointMatch > pm21 = new ArrayList< PointMatch >();

        /*
         * Each layer's images are rendered and prepared once and shared by all
         * its pairs (see BlockMatchingImageCache).  Preparing is exactly what
         * BlockMatching.matchByMaximalPMCC did internally for every call, so
         * the matches are the same as before.
         */
        final BlockMatchingImageCache.Prepared im1 = imageCache == null
                ? BlockMatchingImageCache.prepare( layer1, filter, box, param.layerScale )
                : imageCache.get( pair.a );
        final BlockMatchingImageCache.Prepared im2 = imageCache == null
                ? BlockMatchingImageCache.prepare( layer2, filter, box, param.layerScale )
                : imageCache.get( pair.b );

        final AbstractModel< ? > localSmoothnessFilterModel =
                Util.createModel(param.localModelIndex);

        final int blockRadius =
                Math.max( 16, mpicbg.util.Util.roundPos( param.layerScale * param.blockRadius ) );

        /* scale pixel distances */
        final int searchRadius = ( int )Math.round( param.layerScale * param.searchRadius );
        final double localRegionSigma = param.layerScale * param.localRegionSigma;
        final double maxLocalEpsilon = param.layerScale * param.maxLocalEpsilon;

        if (!layer1Fixed)
        {


            BlockMatching.matchByMaximalPMCCFromPrepared(
                    im1.source,
                    im2.target,
                    im2.targetMask,
                    1.0,
                    ((InvertibleCoordinateTransform) pair.c).createInverse(),
                    blockRadius,
                    blockRadius,
                    searchRadius,
                    searchRadius,
                    param.minR,
                    param.rodR,
                    param.maxCurvatureR,
                    v1,
                    pm12,
                    new ErrorStatistic(1),
                    numThreads);

            if ( Thread.interrupted() )
            {
                throw new InterruptedException("Block matching interrupted.");
            }

            if ( param.useLocalSmoothnessFilter )
            {
                localSmoothnessFilter( localSmoothnessFilterModel, pm12, localRegionSigma,
                        maxLocalEpsilon, param.maxLocalTrust );
            }
        }

        if (!layer2Fixed)
        {
            BlockMatching.matchByMaximalPMCCFromPrepared(
                    im2.source,
                    im1.target,
                    im1.targetMask,
                    1.0,
                    pair.c,
                    blockRadius,
                    blockRadius,
                    searchRadius,
                    searchRadius,
                    param.minR,
                    param.rodR,
                    param.maxCurvatureR,
                    v2,
                    pm21,
                    new ErrorStatistic( 1 ),
                    numThreads );

            if ( Thread.interrupted() )
            {
                throw new InterruptedException("Block matching interrupted.");
            }

            if ( param.useLocalSmoothnessFilter )
            {
                localSmoothnessFilter( localSmoothnessFilterModel, pm21, localRegionSigma, maxLocalEpsilon, param.maxLocalTrust );
            }
        }

//        Utils.log( pair.a + " <> " + pair.b + " spring constant = " + springConstant );


        return new BlockMatchResults(v1, v2, pm12, pm21, layer1Fixed, layer2Fixed, pair);
    }
    
    /**
     * Run {@link AbstractModel#localSmoothnessFilter} on {@code matches} without
     * touching the shared mesh vertices, and keep the matches that pass.
     *
     * <p>The source point of every match is a {@link mpicbg.models.Vertex} of a
     * spring mesh, and the same vertex is the source point in every pair that
     * involves that layer (i,i+1), (i,i+2), (i-1,i), ...  Those pairs are
     * block-matched in parallel.  The filter writes world coordinates into the
     * source points ({@code PointMatch.apply}) and reads them back to measure
     * residuals, so on the shared vertices one pair could read coordinates
     * another pair had just written, and which matches were rejected changed
     * from run to run.</p>
     *
     * <p>Here the filter runs on matches whose source points are private
     * copies; the target points already belong to this pair alone.  Only the
     * decision is taken over: {@code matches} is reduced to the originals
     * whose copies survived, so the springs built later still attach to the
     * real mesh vertices.</p>
     */
    private static void localSmoothnessFilter(
            final AbstractModel< ? > model,
            final List< PointMatch > matches,
            final double sigma,
            final double maxEpsilon,
            final double maxTrust )
    {
        final ArrayList< PointMatch > copies = new ArrayList< PointMatch >( matches.size() );
        final IdentityHashMap< PointMatch, PointMatch > originals = new IdentityHashMap< PointMatch, PointMatch >();
        for ( final PointMatch match : matches )
        {
            final Point p1 = match.getP1();
            final PointMatch copy = new PointMatch(
                    new Point( p1.getL().clone(), p1.getW().clone() ),
                    match.getP2(),
                    match.getWeights() );
            copies.add( copy );
            originals.put( copy, match );
        }

        model.localSmoothnessFilter( copies, copies, sigma, maxEpsilon, maxTrust );

        matches.clear();
        for ( final PointMatch copy : copies )
            matches.add( originals.get( copy ) );
    }
}
