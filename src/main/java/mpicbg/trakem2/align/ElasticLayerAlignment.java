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

package mpicbg.trakem2.align;


import java.awt.Rectangle;
import java.awt.geom.Area;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

import ij.IJ;
import ij.gui.GenericDialog;
import ini.trakem2.Project;
import ini.trakem2.display.Layer;
import ini.trakem2.display.LayerSet;
import ini.trakem2.display.Patch;
import ini.trakem2.display.VectorData;
import ini.trakem2.parallel.ExecutorProvider;
import ini.trakem2.utils.AreaUtils;
import ini.trakem2.utils.Filter;
import ini.trakem2.utils.Utils;
import jitk.spline.ThinPlateR2LogRSplineKernelTransform;
import mpicbg.imagefeatures.Feature;
import mpicbg.imagefeatures.FloatArray2DSIFT;
import mpicbg.models.AbstractModel;
import mpicbg.models.AffineModel2D;
import mpicbg.models.HomographyModel2D;
import mpicbg.models.NotEnoughDataPointsException;
import mpicbg.models.Point;
import mpicbg.models.PointMatch;
import mpicbg.models.RigidModel2D;
import mpicbg.models.SimilarityModel2D;
import mpicbg.models.Spring;
import mpicbg.models.SpringMesh;
import mpicbg.models.Tile;
import mpicbg.models.TileConfiguration;
import mpicbg.models.Transforms;
import mpicbg.models.TranslationModel2D;
import mpicbg.models.Vertex;
import mpicbg.trakem2.align.concurrent.BlockMatchPairCallable;
import mpicbg.trakem2.align.concurrent.BlockMatchingImageCache;
import mpicbg.trakem2.transform.CoordinateTransform;
import mpicbg.trakem2.transform.MovingLeastSquaresTransform2;
import mpicbg.trakem2.transform.ThinPlateSplineTransform;
import mpicbg.trakem2.util.Triple;

/**
 * @author Stephan Saalfeld saalfeld@mpi-cbg.de
 */
public class ElasticLayerAlignment
{
	final static public class Param extends mpicbg.trakem2.align.AbstractLayerAlignmentParam implements Serializable
	{
        private static final long serialVersionUID = 208742614581106404L;

        public boolean isAligned = false;

		public double layerScale = 0.1;
		public float minR = 0.6f;
		public float maxCurvatureR = 10f;
		public float rodR = 0.9f;
		public int searchRadius = 200;
		public int blockRadius = -1;

		public boolean useLocalSmoothnessFilter = true;
		public int localModelIndex = 1;
		public float localRegionSigma = searchRadius;
		public float maxLocalEpsilon = searchRadius / 2;
		public float maxLocalTrust = 3;

		public int resolutionSpringMesh = 16;
		public double stiffnessSpringMesh = 0.1;
		public double dampSpringMesh = 0.9;
		public double maxStretchSpringMesh = 2000.0;
		public int maxIterationsSpringMesh = 1000;
		public int maxPlateauwidthSpringMesh = 200;
		public boolean useLegacyOptimizer = true;

		public boolean useTps = true;

		public boolean setup( final Rectangle box )
		{
			/* Block Matching */
			if ( blockRadius < 0 )
			{
				blockRadius = box.width / resolutionSpringMesh / 2;
			}
			final GenericDialog gdBlockMatching = new GenericDialog( "Elastically align layers: Block Matching parameters" );

			gdBlockMatching.addMessage( "Block Matching:" );
			/* TODO suggest isotropic resolution for this parameter */
			gdBlockMatching.addNumericField( "layer_scale :", layerScale, 2 );
			gdBlockMatching.addNumericField( "search_radius :", searchRadius, 0, 6, "px" );
			gdBlockMatching.addNumericField( "block_radius :", blockRadius, 0, 6, "px" );
			/* TODO suggest a resolution that matches searchRadius */
			gdBlockMatching.addNumericField( "resolution :", resolutionSpringMesh, 0 );

			gdBlockMatching.addMessage( "Correlation Filters:" );
			gdBlockMatching.addNumericField( "minimal_PMCC_r :", minR, 2 );
			gdBlockMatching.addNumericField( "maximal_curvature_ratio :", maxCurvatureR, 2 );
			gdBlockMatching.addNumericField( "maximal_second_best_r/best_r :", rodR, 2 );

			gdBlockMatching.addMessage( "Local Smoothness Filter:" );
			gdBlockMatching.addCheckbox( "use_local_smoothness_filter", useLocalSmoothnessFilter );
			gdBlockMatching.addChoice( "approximate_local_transformation :", Param.modelStrings, Param.modelStrings[ localModelIndex ] );
			gdBlockMatching.addNumericField( "local_region_sigma:", localRegionSigma, 2, 6, "px" );
			gdBlockMatching.addNumericField( "maximal_local_displacement (absolute):", maxLocalEpsilon, 2, 6, "px" );
			gdBlockMatching.addNumericField( "maximal_local_displacement (relative):", maxLocalTrust, 2 );

			gdBlockMatching.addMessage( "Miscellaneous:" );
			gdBlockMatching.addCheckbox( "layers_are_pre-aligned", isAligned );
			gdBlockMatching.addNumericField( "test_maximally :", maxNumNeighbors, 0, 6, "layers" );
			gdBlockMatching.addChoice( "elastic_transformation :", new String[] {"thin plate spline", "moving least squares" },  "thin plate spline" );

			gdBlockMatching.showDialog();

			if ( gdBlockMatching.wasCanceled() )
				return false;

			layerScale = gdBlockMatching.getNextNumber();
			searchRadius = ( int )gdBlockMatching.getNextNumber();
			blockRadius = ( int )gdBlockMatching.getNextNumber();
			resolutionSpringMesh = ( int )gdBlockMatching.getNextNumber();
			minR = ( float )gdBlockMatching.getNextNumber();
			maxCurvatureR = ( float )gdBlockMatching.getNextNumber();
			rodR = ( float )gdBlockMatching.getNextNumber();
			useLocalSmoothnessFilter = gdBlockMatching.getNextBoolean();
			localModelIndex = gdBlockMatching.getNextChoiceIndex();
			localRegionSigma = ( float )gdBlockMatching.getNextNumber();
			maxLocalEpsilon = ( float )gdBlockMatching.getNextNumber();
			maxLocalTrust = ( float )gdBlockMatching.getNextNumber();
			isAligned = gdBlockMatching.getNextBoolean();
			maxNumNeighbors = ( int )gdBlockMatching.getNextNumber();
			useTps = gdBlockMatching.getNextChoiceIndex() == 0;


			if ( !isAligned )
			{
				if ( !setupSIFT( "Elastically align layers: " ) )
					return false;

				/* Geometric filters */

				final GenericDialog gd = new GenericDialog( "Elastically align layers: Geometric filters" );

				gd.addNumericField( "maximal_alignment_error :", maxEpsilon, 2, 6, "px" );
				gd.addNumericField( "minimal_inlier_ratio :", minInlierRatio, 2 );
				gd.addNumericField( "minimal_number_of_inliers :", minNumInliers, 0 );
				gd.addChoice( "approximate_transformation :", Param.modelStrings, Param.modelStrings[ expectedModelIndex ] );
				gd.addCheckbox( "ignore constant background", rejectIdentity );
				gd.addNumericField( "tolerance :", identityTolerance, 2, 6, "px" );
				gd.addNumericField( "give_up_after :", maxNumFailures, 0, 6, "failures" );

				gd.showDialog();

				if ( gd.wasCanceled() )
					return false;

				maxEpsilon = ( float )gd.getNextNumber();
				minInlierRatio = ( float )gd.getNextNumber();
				minNumInliers = ( int )gd.getNextNumber();
				expectedModelIndex = gd.getNextChoiceIndex();
				rejectIdentity = gd.getNextBoolean();
				identityTolerance = ( float )gd.getNextNumber();
				maxNumFailures = ( int )gd.getNextNumber();
			}


			/* Optimization */
			final GenericDialog gdOptimize = new GenericDialog( "Elastically align layers: Optimization" );

			gdOptimize.addMessage( "Approximate Optimizer:" );
			gdOptimize.addChoice( "approximate_transformation :", Param.modelStrings, Param.modelStrings[ desiredModelIndex ] );
			gdOptimize.addNumericField( "maximal_iterations :", maxIterationsOptimize, 0 );
			gdOptimize.addNumericField( "maximal_plateauwidth :", maxPlateauwidthOptimize, 0 );

			gdOptimize.addMessage( "Spring Mesh:" );
			gdOptimize.addNumericField( "stiffness :", stiffnessSpringMesh, 2 );
			gdOptimize.addNumericField( "maximal_stretch :", maxStretchSpringMesh, 2, 6, "px" );
			gdOptimize.addNumericField( "maximal_iterations :", maxIterationsSpringMesh, 0 );
			gdOptimize.addNumericField( "maximal_plateauwidth :", maxPlateauwidthSpringMesh, 0 );
			gdOptimize.addCheckbox("use_legacy_optimizer :", useLegacyOptimizer);

			gdOptimize.showDialog();

			if ( gdOptimize.wasCanceled() )
				return false;

			desiredModelIndex = gdOptimize.getNextChoiceIndex();
			maxIterationsOptimize = ( int )gdOptimize.getNextNumber();
			maxPlateauwidthOptimize = ( int )gdOptimize.getNextNumber();

			stiffnessSpringMesh = gdOptimize.getNextNumber();
			maxStretchSpringMesh = gdOptimize.getNextNumber();
			maxIterationsSpringMesh = ( int )gdOptimize.getNextNumber();
			maxPlateauwidthSpringMesh = ( int )gdOptimize.getNextNumber();
			useLegacyOptimizer = gdOptimize.getNextBoolean();

			return true;
		}

		public Param() {}

		public Param(
				final int SIFTfdBins,
				final int SIFTfdSize,
				final float SIFTinitialSigma,
				final int SIFTmaxOctaveSize,
				final int SIFTminOctaveSize,
				final int SIFTsteps,

				final boolean clearCache,
				final int maxNumThreadsSift,
				final float rod,

				final int desiredModelIndex,
				final int expectedModelIndex,
				final float identityTolerance,
				final boolean isAligned,
				final float maxEpsilon,
				final int maxIterationsOptimize,
				final int maxNumFailures,
				final int maxNumNeighbors,
				final int maxNumThreads,
				final int maxPlateauwidthOptimize,
				final float minInlierRatio,
				final int minNumInliers,
				final boolean multipleHypotheses,
				final boolean widestSetOnly,
				final boolean rejectIdentity,
				final boolean visualize,

				final int blockRadius,
				final double dampSpringMesh,
				final double layerScale,
				final int localModelIndex,
				final float localRegionSigma,
				final float maxCurvatureR,
				final int maxIterationsSpringMesh,
				final float maxLocalEpsilon,
				final float maxLocalTrust,
				final int maxPlateauwidthSpringMesh,
				final boolean useLegacyOptimizer,
				final double maxStretchSpringMesh,
				final float minR,
				final int resolutionSpringMesh,
				final float rodR,
				final int searchRadius,
				final double stiffnessSpringMesh,
				final boolean useLocalSmoothnessFilter,
				final boolean useTps )
		{
			super(
					SIFTfdBins,
					SIFTfdSize,
					SIFTinitialSigma,
					SIFTmaxOctaveSize,
					SIFTminOctaveSize,
					SIFTsteps,
					clearCache,
					maxNumThreadsSift,
					rod,
					desiredModelIndex,
					expectedModelIndex,
					identityTolerance,
					maxEpsilon,
					maxIterationsOptimize,
					maxNumFailures,
					maxNumNeighbors,
					maxNumThreads,
					maxPlateauwidthOptimize,
					minInlierRatio,
					minNumInliers,
					multipleHypotheses,
					widestSetOnly,
					rejectIdentity,
					visualize );

			this.isAligned = isAligned;
			this.blockRadius = blockRadius;
			this.dampSpringMesh = dampSpringMesh;
			this.layerScale = layerScale;
			this.localModelIndex = localModelIndex;
			this.localRegionSigma = localRegionSigma;
			this.maxCurvatureR = maxCurvatureR;
			this.maxIterationsSpringMesh = maxIterationsSpringMesh;
			this.maxLocalEpsilon = maxLocalEpsilon;
			this.maxLocalTrust = maxLocalTrust;
			this.maxPlateauwidthSpringMesh = maxPlateauwidthSpringMesh;
			this.useLegacyOptimizer = useLegacyOptimizer;
			this.maxStretchSpringMesh = maxStretchSpringMesh;
			this.minR = minR;
			this.resolutionSpringMesh = resolutionSpringMesh;
			this.rodR = rodR;
			this.searchRadius = searchRadius;
			this.stiffnessSpringMesh = stiffnessSpringMesh;
			this.useLocalSmoothnessFilter = useLocalSmoothnessFilter;
			this.useTps = useTps;
		}

		@Override
		public Param clone()
		{
			return new Param(
					ppm.sift.fdBins,
					ppm.sift.fdSize,
					ppm.sift.initialSigma,
					ppm.sift.maxOctaveSize,
					ppm.sift.minOctaveSize,
					ppm.sift.steps,

					ppm.clearCache,
					ppm.maxNumThreadsSift,
					ppm.rod,

					desiredModelIndex,
					expectedModelIndex,
					identityTolerance,
					isAligned,
					maxEpsilon,
					maxIterationsOptimize,
					maxNumFailures,
					maxNumNeighbors,
					maxNumThreads,
					maxPlateauwidthOptimize,
					minInlierRatio,
					minNumInliers,
					multipleHypotheses,
					widestSetOnly,
					rejectIdentity,
					visualize,

					blockRadius,
					dampSpringMesh,
					layerScale,
					localModelIndex,
					localRegionSigma,
					maxCurvatureR,
					maxIterationsSpringMesh,
					maxLocalEpsilon,
					maxLocalTrust,
					maxPlateauwidthSpringMesh,
					useLegacyOptimizer,
					maxStretchSpringMesh,
					minR,
					resolutionSpringMesh,
					rodR,
					searchRadius,
					stiffnessSpringMesh,
					useLocalSmoothnessFilter,
					useTps );
		}
	}

	final static Param p = new Param();


	final static private String layerName( final Layer layer )
	{
		return new StringBuffer( "layer z=" )
			.append( String.format( "%.3f", layer.getZ() ) )
			.append( " `" )
			.append( layer.getTitle() )
			.append( "'" )
			.toString();

	}

	@SuppressWarnings( "deprecation" )
	final public void exec(
			final Param param,
			final Project project,
			final List< Layer > layerRange,
			final Set< Layer > fixedLayers,
			final Set< Layer > emptyLayers,
			final Rectangle box,
			final boolean propagateTransformBefore,
			final boolean propagateTransformAfter,
			final Filter< Patch > filter ) throws Exception
	{
		/* create tiles and models for all layers */
		final ArrayList< Tile< ? > > tiles = new ArrayList< Tile< ? > >();
		for ( int i = 0; i < layerRange.size(); ++i )
		{
			switch ( param.desiredModelIndex )
			{
			case 0:
				tiles.add( new Tile< TranslationModel2D >( new TranslationModel2D() ) );
				break;
			case 1:
				tiles.add( new Tile< RigidModel2D >( new RigidModel2D() ) );
				break;
			case 2:
				tiles.add( new Tile< SimilarityModel2D >( new SimilarityModel2D() ) );
				break;
			case 3:
				tiles.add( new Tile< AffineModel2D >( new AffineModel2D() ) );
				break;
			case 4:
				tiles.add( new Tile< HomographyModel2D >( new HomographyModel2D() ) );
				break;
			default:
				return;
			}
		}

		/* collect all pairs of slices for which a model could be found */
		final ArrayList< Triple< Integer, Integer, AbstractModel< ? > > > pairs =
                new ArrayList< Triple< Integer, Integer, AbstractModel< ? > > >();


		if ( !param.isAligned )
		{
			final long tSift = System.currentTimeMillis();
		    preAlignStack(param, project, layerRange, box, filter, pairs);
			Utils.log( "SIFT pre-alignment took " + ( System.currentTimeMillis() - tSift ) + " ms" );
		}
		else
		{
			for ( int i = 0; i < layerRange.size(); ++i )
			{
				final int range = Math.min( layerRange.size(), i + param.maxNumNeighbors + 1 );

				for ( int j = i + 1; j < range; ++j )
				{
					pairs.add(new Triple< Integer, Integer, AbstractModel< ? > >(
                            i, j, new TranslationModel2D() ) );
				}
			}
		}

		/* Elastic alignment */

		/* Initialization */
		final TileConfiguration initMeshes = new TileConfiguration();

		final int meshWidth = ( int )Math.ceil( box.width * param.layerScale );
		final int meshHeight = ( int )Math.ceil( box.height * param.layerScale );

		final ArrayList< SpringMesh > meshes = new ArrayList< SpringMesh >( layerRange.size() );
		for ( int i = 0; i < layerRange.size(); ++i )
        {
			meshes.add(
					new SpringMesh(
							param.resolutionSpringMesh,
							meshWidth,
							meshHeight,
							param.stiffnessSpringMesh,
							param.maxStretchSpringMesh * param.layerScale,
							param.dampSpringMesh ) );
        }

		//final int blockRadius = Math.max( 32, meshWidth / p.resolutionSpringMesh / 2 );
		final int blockRadius = Math.max( 16, mpicbg.util.Util.roundPos( param.layerScale * param.blockRadius ) );

		Utils.log( "effective block radius = " + blockRadius );

		/*
		 * Block matching, many layer pairs at once.
		 *
		 * Each layer is rendered and prepared once (BlockMatchingImageCache)
		 * instead of once per pair, about 2 x maxNumNeighbors times.  Pairs run
		 * in parallel, each searching its blocks single-threaded, so there are
		 * no nested thread pools.  Pairs are submitted in layer order and at
		 * most 2 x (pairs at once) are queued or running, so a layer's images
		 * are dropped soon after its last pair and only a sliding window of
		 * layers is held in memory.
		 */
		final long tBlockMatching = System.currentTimeMillis();

		final ArrayList< Triple< Integer, Integer, AbstractModel< ? > > > pairsToMatch =
				new ArrayList< Triple< Integer, Integer, AbstractModel< ? > > >( pairs.size() );
		final int[] layerUses = new int[ layerRange.size() ];
		for ( final Triple< Integer, Integer, AbstractModel< ? > > pair : pairs )
		{
			if ( fixedLayers.contains( layerRange.get( pair.a ) ) && fixedLayers.contains( layerRange.get( pair.b ) ) )
				continue;
			pairsToMatch.add( pair );
			++layerUses[ pair.a ];
			++layerUses[ pair.b ];
		}

		final int numThreads = Math.max( 1, param.maxNumThreads );
		final int pairsAtOnce = Math.max( 1, Math.min( numThreads, pairsToMatch.size() ) );
		final int threadsPerPair = Math.max( 1, numThreads / pairsAtOnce );
		/* ExecutorProvider semantics: runs (number of cores / threadsPerPair) pairs at a time */
		final ExecutorService service = ExecutorProvider.getExecutorService( threadsPerPair );
		final Semaphore queued = new Semaphore( 2 * pairsAtOnce );

		final BlockMatchingImageCache imageCache =
				new BlockMatchingImageCache( layerRange, filter, box, param.layerScale, layerUses );

		/* free memory once, not before every pair: pairs now run concurrently */
		project.getLoader().releaseAll();

		final ArrayList< BlockMatchPairCallable.BlockMatchResults > blockMatchResults =
				new ArrayList< BlockMatchPairCallable.BlockMatchResults >( pairsToMatch.size() );
		try
		{
			final ArrayList< Future< BlockMatchPairCallable.BlockMatchResults > > futures =
					new ArrayList< Future< BlockMatchPairCallable.BlockMatchResults > >( pairsToMatch.size() );

			for ( final Triple< Integer, Integer, AbstractModel< ? > > pair : pairsToMatch )
			{
				final Layer layer1 = layerRange.get( pair.a );
				final Layer layer2 = layerRange.get( pair.b );

				final BlockMatchPairCallable bmpc = new BlockMatchPairCallable(
						pair,
						layerRange,
						fixedLayers.contains( layer1 ), fixedLayers.contains( layer2 ),
						filter,
						param,
						meshes.get( pair.a ).getVertices(), meshes.get( pair.b ).getVertices(),
						box,
						imageCache,
						threadsPerPair );

				queued.acquire();
				futures.add( service.submit( new Callable< BlockMatchPairCallable.BlockMatchResults >()
				{
					@Override
					public BlockMatchPairCallable.BlockMatchResults call() throws Exception
					{
						try
						{
							return bmpc.call();
						}
						finally
						{
							queued.release();
						}
					}
				} ) );
			}

			for ( final Future< BlockMatchPairCallable.BlockMatchResults > future : futures )
				blockMatchResults.add( future.get() );
		}
		finally
		{
			/* also interrupts running pairs if one failed or we were interrupted */
			service.shutdownNow();
		}

		Utils.log( "Block matching " + pairsToMatch.size() + " layer pairs (" + pairsAtOnce + " at once) took " +
				( System.currentTimeMillis() - tBlockMatching ) + " ms" );

        for (final BlockMatchPairCallable.BlockMatchResults results : blockMatchResults)
        {
            final Collection<PointMatch> pm12 = results.pm12, pm21 = results.pm21;
            final Triple<Integer, Integer, AbstractModel<?>> pair = results.pair;
            final Tile< ? > t1 = tiles.get( pair.a );
            final Tile< ? > t2 = tiles.get( pair.b );
            final SpringMesh m1 = meshes.get( pair.a );
            final SpringMesh m2 = meshes.get( pair.b );
            final double springConstant  = 1.0 / ( pair.b - pair.a );
            final boolean layer1Fixed = results.layer1Fixed;
            final boolean layer2Fixed = results.layer2Fixed;

            if (layer1Fixed)
            {
                initMeshes.fixTile( t1 );
            }
            else
            {
                if ( param.useLocalSmoothnessFilter )
                {
                    Utils.log( pair.a + " > " + pair.b + ": " + pm12.size() +
                            " candidates passed local smoothness filter." );
                }
                else
                {
                    Utils.log( pair.a + " > " + pair.b + ": found " + pm12.size() +
                            " correspondences." );
                }

                for ( final PointMatch pm : pm12 )
                {
                    final Vertex p1 = ( Vertex )pm.getP1();
                    final Vertex p2 = new Vertex( pm.getP2() );
                    p1.addSpring( p2, new Spring( 0, springConstant ) );
                    m2.addPassiveVertex( p2 );
                }

                /*
                * adding Tiles to the initialing TileConfiguration, adding a Tile
                * multiple times does not harm because the TileConfiguration is
                * backed by a Set.
                */
                if ( pm12.size() > pair.c.getMinNumMatches() )
                {
                    initMeshes.addTile( t1 );
                    initMeshes.addTile( t2 );
                    t1.connect( t2, pm12 );
                }
            }


            if ( layer2Fixed )
                initMeshes.fixTile( t2 );
            else
            {
                if ( param.useLocalSmoothnessFilter )
                {
                    Utils.log( pair.a + " < " + pair.b + ": " + pm21.size() +
                            " candidates passed local smoothness filter." );
                }
                else
                {
                    Utils.log( pair.a + " < " + pair.b + ": found " + pm21.size() +
                            " correspondences." );
                }

                for ( final PointMatch pm : pm21 )
                {
                    final Vertex p1 = ( Vertex )pm.getP1();
                    final Vertex p2 = new Vertex( pm.getP2() );
                    p1.addSpring( p2, new Spring( 0, springConstant ) );
                    m1.addPassiveVertex( p2 );
                }

                /*
                * adding Tiles to the initialing TileConfiguration, adding a Tile
                * multiple times does not harm because the TileConfiguration is
                * backed by a Set.
                */
                if ( pm21.size() > pair.c.getMinNumMatches() )
                {
                    initMeshes.addTile( t1 );
                    initMeshes.addTile( t2 );
                    t2.connect( t1, pm21 );
                }
            }

            Utils.log( pair.a + " <> " + pair.b + " spring constant = " + springConstant );

        }

        /*
         * Pre-align by optimizing one approximate (translation ... homography)
         * model per layer.  This is the "Approximate Optimizer" of the dialog,
         * so it takes that section's iteration limits, not the spring mesh's.
         */
		initMeshes.optimize(
				param.maxEpsilon * param.layerScale,
				param.maxIterationsOptimize,
				param.maxPlateauwidthOptimize );
		for ( int i = 0; i < layerRange.size(); ++i )
			meshes.get( i ).init( tiles.get( i ).getModel() );

		/*
		 * Optimize the meshes.  Each iteration's phases run over the meshes in
		 * parallel; mpicbg combines the per-mesh results in mesh order, so the
		 * result is the same as optimizing serially.
		 */
		final ExecutorService meshService = ExecutorProvider.getExecutorService( 1 );
		try
		{
			final long t0 = System.currentTimeMillis();
			Utils.log( "Optimizing spring meshes..." );

			if ( param.useLegacyOptimizer )
			{
				Utils.log( "  ...using legacy optimizer...");
				SpringMesh.optimizeMeshes2(
						meshes,
						param.maxEpsilon * param.layerScale,
						param.maxIterationsSpringMesh,
						param.maxPlateauwidthSpringMesh,
						param.visualize,
						meshService );
			}
			else
			{
				SpringMesh.optimizeMeshes(
						meshes,
						param.maxEpsilon * param.layerScale,
						param.maxIterationsSpringMesh,
						param.maxPlateauwidthSpringMesh,
						0.5, // the default maxStepSize of the overloads without it
						param.visualize,
						meshService );
			}

			Utils.log("Done optimizing spring meshes. Took " + (System.currentTimeMillis() - t0) + " ms");

		}
		catch ( final NotEnoughDataPointsException e )
		{
			Utils.log( "There were not enough data points to get the spring mesh optimizing." );
			e.printStackTrace();
			return;
		}
		catch ( final InterruptedException e )
		{
			Utils.log( "Spring mesh optimization interrupted.  No transformations were applied." );
			Thread.currentThread().interrupt();
			return;
		}
		finally
		{
			meshService.shutdownNow();
		}

		/* translate relative to bounding box */
		for ( final SpringMesh mesh : meshes )
		{
			for ( final PointMatch pm : mesh.getVA().keySet() )
			{
				final Point p1 = pm.getP1();
				final Point p2 = pm.getP2();
				final double[] l = p1.getL();
				final double[] w = p2.getW();
				l[ 0 ] = l[ 0 ] / param.layerScale + box.x;
				l[ 1 ] = l[ 1 ] / param.layerScale + box.y;
				w[ 0 ] = w[ 0 ] / param.layerScale + box.x;
				w[ 1 ] = w[ 1 ] / param.layerScale + box.y;
			}
		}

		/* free memory */
		project.getLoader().releaseAll();

		final Layer first = layerRange.get( 0 );
		final List< Layer > layers = first.getParent().getLayers();

        final LayerSet ls = first.getParent();
        final Area infArea = AreaUtils.infiniteArea();
        final List<VectorData> vectorData = new ArrayList<VectorData>();
        for (final Layer layer : ls.getLayers()) {
            vectorData.addAll(
                    Utils.castCollection(layer.getDisplayables(VectorData.class, false, true),
                            VectorData.class, true));
        }
        vectorData.addAll(Utils.castCollection(ls.getZDisplayables(VectorData.class, true),
                VectorData.class, true));

		/*
		 * Transfer the layer transforms into patch transforms, in parallel
		 * across layers.  Previously layers were done one after the other, with
		 * threads only over the patches of one layer, so stacks with one or a
		 * few tiles per layer ran on about one core.
		 *
		 * Layers propagated before the range take the first mesh's transform,
		 * those after it the last mesh's, as before.
		 */
		final long tApply = System.currentTimeMillis();

		final ArrayList< Layer > targetLayers = new ArrayList< Layer >();
		final ArrayList< Integer > meshOfTargetLayer = new ArrayList< Integer >();
		if ( propagateTransformBefore )
		{
			final int firstLayerIndex = ls.getLayerIndex( first.getId() );
			for ( int i = 0; i < firstLayerIndex; ++i )
			{
				targetLayers.add( layers.get( i ) );
				meshOfTargetLayer.add( 0 );
			}
		}
		if ( propagateTransformAfter )
		{
			final int lastLayerIndex = ls.getLayerIndex( layerRange.get( layerRange.size() - 1 ).getId() );
			for ( int i = lastLayerIndex + 1; i < layers.size(); ++i )
			{
				targetLayers.add( layers.get( i ) );
				meshOfTargetLayer.add( meshes.size() - 1 );
			}
		}
		for ( int l = 0; l < layerRange.size(); ++l )
		{
			targetLayers.add( layerRange.get( l ) );
			meshOfTargetLayer.add( l );
		}

		final CoordinateTransform[] meshTransforms = new CoordinateTransform[ meshes.size() ];
		final ExecutorService applyService = ExecutorProvider.getExecutorService( 1 );
		try
		{
			/* fit one TPS or MLS transform per mesh */
			final ArrayList< Future< ? > > fits = new ArrayList< Future< ? > >( meshes.size() );
			for ( int m = 0; m < meshes.size(); ++m )
			{
				final int mi = m;
				fits.add( applyService.submit( new Callable< Void >()
				{
					@Override
					public Void call() throws Exception
					{
						meshTransforms[ mi ] = makeLayerTransform( param, meshes.get( mi ).getVA().keySet() );
						return null;
					}
				} ) );
			}
			for ( final Future< ? > fit : fits )
				fit.get();

			/* append it to every patch of every target layer, one task per patch */
			final ArrayList< Future< ? > > applies = new ArrayList< Future< ? > >();
			for ( int k = 0; k < targetLayers.size(); ++k )
			{
				final CoordinateTransform ct = meshTransforms[ meshOfTargetLayer.get( k ) ];
				for ( final Patch patch : AlignmentUtils.filterPatches( targetLayers.get( k ), filter ) )
				{
					applies.add( applyService.submit( new Runnable()
					{
						@Override
						public void run()
						{
							try
							{
								mpicbg.trakem2.align.Util.applyLayerTransformToPatch( patch, ct.copy() );
							}
							catch ( final Exception e )
							{
								/* as before: report and carry on with the other patches */
								e.printStackTrace();
							}
						}
					} ) );
				}
			}

			IJ.showStatus( "Applying transformation to patches ..." );
			for ( int i = 0; i < applies.size(); ++i )
			{
				applies.get( i ).get();
				IJ.showProgress( i + 1, applies.size() );
			}
		}
		catch ( final InterruptedException e )
		{
			Utils.log( "Interrupted during applying transformations to patches.  Not all patches have been updated.  Re-generate mipmaps manually." );
			Thread.currentThread().interrupt();
			return;
		}
		finally
		{
			applyService.shutdownNow();
		}

		/*
		 * Vector data stays serial and runs after the patches: objects such as
		 * AreaTrees span layers and must not be transformed from two threads
		 * at once.  Same layer order as before.
		 */
		for ( int k = 0; k < targetLayers.size(); ++k )
		{
			final CoordinateTransform ct = meshTransforms[ meshOfTargetLayer.get( k ) ];
			for ( final VectorData vd : vectorData )
				vd.apply( targetLayers.get( k ), infArea, ct );
		}

		Utils.log( "Applying transformations to " + targetLayers.size() + " layers took " + ( System.currentTimeMillis() - tApply ) + " ms" );

		/* update patch mipmaps */
		final int firstLayerIndex;
		final int lastLayerIndex;

		if ( propagateTransformBefore )
			firstLayerIndex = 0;
		else
		{
			firstLayerIndex = first.getParent().getLayerIndex( first.getId() );
		}
		if ( propagateTransformAfter )
			 lastLayerIndex = layers.size() - 1;
		else
		{
			final Layer last = layerRange.get( layerRange.size() - 1 );
			lastLayerIndex = last.getParent().getLayerIndex( last.getId() );
		}

		for ( int i = firstLayerIndex; i <= lastLayerIndex; ++i )
		{
			final Layer layer = layers.get( i );
			if ( !( emptyLayers.contains( layer ) || fixedLayers.contains( layer ) ) )
			{
				for ( final Patch patch : AlignmentUtils.filterPatches( layer, filter ) )
					patch.updateMipMaps();
			}
		}

		Utils.log( "Done." );
	}

	/**
	 * Build the transform that is applied to a layer from its optimized
	 * spring mesh: a thin plate spline or a moving least squares transform,
	 * as chosen by {@link Param#useTps}.  Every layer, inside the aligned
	 * range or propagated before or after it, must go through here so that
	 * the whole stack uses one kind of transform.
	 */
	final static protected CoordinateTransform makeLayerTransform( final Param param, final Set< PointMatch > matches ) throws Exception
	{
		if ( param.useTps )
			return makeTPS( matches );

		final MovingLeastSquaresTransform2 mls = new MovingLeastSquaresTransform2();
		mls.setMatches( matches );
		return mls;
	}

	final static protected ThinPlateSplineTransform makeTPS( final Set< PointMatch > matches ) throws Exception
	{
		final double[][] srcPts = new double[ 2 ][ matches.size() ];
		final double[][] tgtPts = new double[ 2 ][ matches.size() ];
		int i = 0;
		for ( final PointMatch match : matches ) {
			final double[] srcPt = match.getP1().getL();
			final double[] tgtPt = match.getP2().getW();
			srcPts[ 0 ][ i ] = srcPt[ 0 ];
			srcPts[ 1 ][ i ] = srcPt[ 1 ];
			tgtPts[ 0 ][ i ] = tgtPt[ 0 ];
			tgtPts[ 1 ][ i ] = tgtPt[ 1 ];
			++i;
		}

		final ThinPlateR2LogRSplineKernelTransform tps = new ThinPlateR2LogRSplineKernelTransform(2, srcPts, tgtPts);

		return new ThinPlateSplineTransform( tps );
	}

	final static protected void applyTransformToLayer( final Layer layer, final CoordinateTransform mlt, final Filter< Patch > filter ) throws InterruptedException
	{
		/*
		 * Setting a transformation to a patch can take some time because
		 * the new bounding box needs to be estimated which requires the
		 * TransformMesh to be generated and all vertices iterated.
		 *
		 * Therefore multithreading.
		 */
		final List< Patch > patches = AlignmentUtils.filterPatches( layer, filter );

		final ArrayList< Thread > applyThreads = new ArrayList< Thread >( p.maxNumThreads );
		final AtomicInteger ai = new AtomicInteger( 0 );
		for ( int t = 0; t < p.maxNumThreads; ++t )
		{
			final Thread thread = new Thread(
					new Runnable()
					{
						@Override
						final public void run()
						{
							try
							{
								for ( int i = ai.getAndIncrement(); i < patches.size() && !Thread.interrupted(); i = ai.getAndIncrement() )
									mpicbg.trakem2.align.Util.applyLayerTransformToPatch( patches.get( i ), mlt.copy() );
							}
							catch ( final Exception e )
							{
								e.printStackTrace();
							}
						}
					} );
			applyThreads.add( thread );
			thread.start();
		}

		for ( final Thread thread : applyThreads )
			thread.join();
	}


	/**
	 * Stateful.  Changing the parameters of this instance.  Do not use in parallel.
	 *
	 * @param layerRange
	 * @param fixedLayers
	 * @param propagateTransformBefore
	 * @param propagateTransformAfter
	 * @param fov
	 * @param filter
	 * @throws Exception
	 */
	final public void exec(
			final Project project,
			final List< Layer > layerRange,
			final Set< Layer > fixedLayers,
			final boolean propagateTransformBefore,
			final boolean propagateTransformAfter,
			final Rectangle fov,
			final Filter< Patch > filter ) throws Exception
	{
		Rectangle box = null;
		final HashSet< Layer > emptyLayers = new HashSet< Layer >();
		for ( final Iterator< Layer > it = layerRange.iterator(); it.hasNext(); )
		{
			/* remove empty layers */
			final Layer la = it.next();
			if ( !la.contains( Patch.class, true ) )
			{
				emptyLayers.add( la );
//				it.remove();
			}
			else
			{
				/* accumulate boxes */
				if ( null == box ) // The first layer:
					box = la.getMinimalBoundingBox( Patch.class, true );
				else
					box = box.union( la.getMinimalBoundingBox( Patch.class, true ) );
			}
		}

		if ( box == null )
			box = new Rectangle();

		if ( fov != null )
			box = box.intersection( fov );

		if ( box.width <= 0 || box.height <= 0 )
		{
			Utils.log( "Bounding box empty." );
			return;
		}

		if ( layerRange.size() == emptyLayers.size() )
		{
			Utils.log( "All layers in range are empty!" );
			return;
		}

		/* do not work if there is only one layer selected */
		if ( layerRange.size() - emptyLayers.size() < 2 )
		{
			Utils.log( "All except one layer in range are empty!" );
			return;
		}

		if ( !p.setup( box ) ) return;

		exec( p.clone(), project, layerRange, fixedLayers, emptyLayers, box, propagateTransformBefore, propagateTransformAfter, filter );
	}

    private void preAlignStack(final Param param, final Project project,
                               final List<Layer> layerRange, final Rectangle box,
                               final Filter<Patch> filter,
                               final ArrayList< Triple< Integer, Integer, AbstractModel< ? > > > pairs)
    {
        final double scale = Math.min( 1.0, Math.min( ( double )param.ppm.sift.maxOctaveSize / ( double )box.width, ( double )param.ppm.sift.maxOctaveSize / ( double )box.height ) );

        /* extract and save features, overwrite cached files if requested */
        try
        {
            AlignmentUtils.extractAndSaveLayerFeatures( layerRange, box, scale, filter, param.ppm.sift, param.ppm.clearCache, param.ppm.maxNumThreadsSift );
        }
        catch ( final Exception e )
        {
            return;
        }

        /* match and filter feature correspondences */
        final double pointMatchScale = param.layerScale / scale;

        for ( int i = 0; i < layerRange.size(); ++i )
        {
            /* count consecutive failures for this reference layer only */
            int numFailures = 0;

            final ArrayList< Thread > threads = new ArrayList< Thread >( param.maxNumThreads );

            final int sliceA = i;
            final Layer layerA = layerRange.get( i );
            final int range = Math.min( layerRange.size(), i + param.maxNumNeighbors + 1 );

            final String layerNameA = layerName( layerA );

            /*
             * The label must sit on the loop itself: on the loop body,
             * `break J` would only end the current batch of threads and the
             * search would carry on past the gap.
             */
J:          for ( int j = i + 1; j < range; )
            {
                final int numThreads = Math.min( param.maxNumThreads, range - j );
                final ArrayList< Triple< Integer, Integer, AbstractModel< ? > > > models =
                        new ArrayList< Triple< Integer, Integer, AbstractModel< ? > > >( numThreads );

                for ( int k = 0; k < numThreads; ++k )
                    models.add( null );

                for ( int t = 0;  t < numThreads && j < range; ++t, ++j )
                {
                    final int ti = t;
                    final int sliceB = j;
                    final Layer layerB = layerRange.get( j );

                    final String layerNameB = layerName( layerB );

                    final Thread thread = new Thread()
                    {
                        @Override
                        public void run()
                        {
                            IJ.showProgress( sliceA, layerRange.size() - 1 );

                            Utils.log( "matching " + layerNameB + " -> " + layerNameA + "..." );

                            ArrayList< PointMatch > candidates = null;
                            if ( !param.ppm.clearCache )
                                candidates = mpicbg.trakem2.align.Util.deserializePointMatches(
                                        project, param.ppm, "layer", layerB.getId(), layerA.getId() );

                            if ( null == candidates )
                            {
                                final ArrayList< Feature > fs1 = mpicbg.trakem2.align.Util.deserializeFeatures(
                                        project, param.ppm.sift, "layer", layerA.getId() );
                                final ArrayList< Feature > fs2 = mpicbg.trakem2.align.Util.deserializeFeatures(
                                        project, param.ppm.sift, "layer", layerB.getId() );
                                candidates = new ArrayList< PointMatch >( FloatArray2DSIFT.createMatches( fs2, fs1, param.ppm.rod ) );

                                /* scale the candidates */
                                for ( final PointMatch pm : candidates )
                                {
                                    final Point p1 = pm.getP1();
                                    final Point p2 = pm.getP2();
                                    final double[] l1 = p1.getL();
                                    final double[] w1 = p1.getW();
                                    final double[] l2 = p2.getL();
                                    final double[] w2 = p2.getW();

                                    l1[ 0 ] *= pointMatchScale;
                                    l1[ 1 ] *= pointMatchScale;
                                    w1[ 0 ] *= pointMatchScale;
                                    w1[ 1 ] *= pointMatchScale;
                                    l2[ 0 ] *= pointMatchScale;
                                    l2[ 1 ] *= pointMatchScale;
                                    w2[ 0 ] *= pointMatchScale;
                                    w2[ 1 ] *= pointMatchScale;

                                }

                                if ( !mpicbg.trakem2.align.Util.serializePointMatches(
                                        project, param.ppm, "layer", layerB.getId(), layerA.getId(), candidates ) )
                                    Utils.log( "Could not store point match candidates for layers " + layerNameB + " and " + layerNameA + "." );
                            }

                            AbstractModel< ? > model;
                            switch ( param.expectedModelIndex )
                            {
                                case 0:
                                    model = new TranslationModel2D();
                                    break;
                                case 1:
                                    model = new RigidModel2D();
                                    break;
                                case 2:
                                    model = new SimilarityModel2D();
                                    break;
                                case 3:
                                    model = new AffineModel2D();
                                    break;
                                case 4:
                                    model = new HomographyModel2D();
                                    break;
                                default:
                                    return;
                            }

                            final ArrayList< PointMatch > inliers = new ArrayList< PointMatch >();

                            boolean modelFound;
                            boolean again = false;
                            try
                            {
                                do
                                {
                                    again = false;
                                    modelFound = model.filterRansac(
                                            candidates,
                                            inliers,
                                            1000,
                                            param.maxEpsilon * param.layerScale,
                                            param.minInlierRatio,
                                            param.minNumInliers,
                                            3 );
                                    if ( modelFound && param.rejectIdentity )
                                    {
                                        final ArrayList< Point > points = new ArrayList< Point >();
                                        PointMatch.sourcePoints( inliers, points );
                                        if ( Transforms.isIdentity( model, points, param.identityTolerance *  param.layerScale ) )
                                        {
                                            IJ.log( "Identity transform for " + inliers.size() + " matches rejected." );
                                            candidates.removeAll( inliers );
                                            inliers.clear();
                                            again = true;
                                        }
                                    }
                                }
                                while ( again );
                            }
                            catch ( final NotEnoughDataPointsException e )
                            {
                                modelFound = false;
                            }

                            if ( modelFound )
                            {
                                Utils.log( layerNameB + " -> " + layerNameA + ": " + inliers.size() + " corresponding features with an average displacement of " + ( PointMatch.meanDistance( inliers ) / param.layerScale ) + "px identified." );
                                Utils.log( "Estimated transformation model: " + model );
                                models.set( ti, new Triple< Integer, Integer, AbstractModel< ? > >( sliceA, sliceB, model ) );
                            }
                            else
                            {
                                Utils.log( layerNameB + " -> " + layerNameA + ": no correspondences found." );
                                return;
                            }
                        }
                    };
                    threads.add( thread );
                    thread.start();
                }

                try
                {
                    for ( final Thread thread : threads )
                        thread.join();
                }
                catch ( final InterruptedException e )
                {
                    Utils.log( "Establishing feature correspondences interrupted." );
                    for ( final Thread thread : threads )
                        thread.interrupt();
                    try
                    {
                        for ( final Thread thread : threads )
                            thread.join();
                    }
                    catch ( final InterruptedException f ) {}
                    return;
                }

                threads.clear();

                /* collect successfully matches pairs and break the search on gaps */
                for ( int t = 0; t < models.size(); ++t )
                {
                    final Triple< Integer, Integer, AbstractModel< ? > > pair = models.get( t );
                    if ( pair == null )
                    {
                        if ( ++numFailures > param.maxNumFailures )
                        {
                            break J;
                        }
                    }
                    else
                    {
                        numFailures = 0;
                        pairs.add( pair );
                    }
                }
            }
        }
    }


	/**
	 * Stateful.  Changing the parameters of this instance.  Do not use in parallel.
	 *
	 * @param layerSet
	 * @param firstIn
	 * @param lastIn
	 * @param propagateTransformBefore
	 * @param propagateTransformAfter
	 * @param fov
	 * @param filter
	 */
	final public void exec(
			final LayerSet layerSet,
			final int firstIn,
			final int lastIn,
			final int ref,
			final boolean propagateTransformBefore,
			final boolean propagateTransformAfter,
			final Rectangle fov,
			final Filter< Patch > filter ) throws Exception
	{
		final int first = Math.min( firstIn, lastIn );
		final int last = Math.max( firstIn, lastIn );

		/* always first index first despite the method would return inverse order if last > first */
		final List< Layer > layerRange = layerSet.getLayers( first, last );
		final HashSet< Layer > fixedLayers = new HashSet< Layer >();

		/* layerRange is ascending, so index from the smaller end, not from firstIn */
		if ( ref >= first && ref <= last )
			fixedLayers.add( layerRange.get( ref - first ) );

		Utils.log( layerRange.size() + "" );

		exec( layerSet.getProject(), layerRange, fixedLayers, propagateTransformBefore, propagateTransformAfter, fov, filter );
	}


	/**
	 * Stateful.  Changing the parameters of this instance.  Do not use in parallel.
	 *
	 * @param layerSet
	 * @param firstIn
	 * @param lastIn
	 * @param ref
	 * @param propagateTransform
	 * @param fov
	 * @param filter
	 */
	final public void exec(
			final LayerSet layerSet,
			final int firstIn,
			final int lastIn,
			final int ref,
			final boolean propagateTransform,
			final Rectangle fov,
			final Filter< Patch > filter ) throws Exception
	{
		if ( firstIn < lastIn )
			exec( layerSet, firstIn, lastIn, ref, false, propagateTransform, fov, filter );
		else
			exec( layerSet, firstIn, lastIn, ref, propagateTransform, false, fov, filter );
	}

	/**
	 * Stateful.  Changing the parameters of this instance.  Do not use in parallel.
	 *
	 * @param layerSet
	 * @param firstIn
	 * @param lastIn
	 * @param ref1
	 * @param ref2
	 * @param propagateTransformAfter
	 * @param fov
	 * @param filter
	 */
	final public void exec(
			final LayerSet layerSet,
			final int firstIn,
			final int lastIn,
			final int ref1,
			final int ref2,
			final boolean propagateTransformBefore,
			final boolean propagateTransformAfter,
			final Rectangle fov,
			final Filter< Patch > filter ) throws Exception
	{
		final int first = Math.min( firstIn, lastIn );
		final int last = Math.max( firstIn, lastIn );

		/* always first index first despite the method would return inverse order if last > first */
		final List< Layer > layerRange = layerSet.getLayers( first, last );
		final HashSet< Layer > fixedLayers = new HashSet< Layer >();

		if ( ref1 >= first && ref1 <= last )
			fixedLayers.add( layerRange.get( ref1 - first ) );
		if ( ref2 >= first && ref2 <= last )
			fixedLayers.add( layerRange.get( ref2 - first ) );

		Utils.log( layerRange.size() + "" );

		exec( layerSet.getProject(), layerRange, fixedLayers, propagateTransformBefore, propagateTransformAfter, fov, filter );
	}
}
